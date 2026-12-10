# Third-party notices

## Anime4K
- Source: https://github.com/bloc97/Anime4K (v3.2, `glsl/Upscale/Anime4K_Upscale_CNN_x2_M.glsl`)
- Copyright (c) 2019-2021 bloc97 — MIT License (`app/src/main/assets/anime4k/LICENSE`)
- Use: GPU CNN upscaler for the thermal display (`pipeline/Anime4kGpu.kt`); the shader
  file is shipped unmodified and wrapped for GLES 3.0 at runtime.

## Magnity / Elo camera SDK — proprietary, not covered by this repository's licence
- Files: `libcoresdk.so` (arm64), `cn.com.magnity.coresdk.*` Java classes, vendor AAR
  files under `android2/lib/`.
- Owner: Magnity Technologies / Elo Touch (respectively). All rights reserved by them.
- This project links against the SDK to talk to the camera. No licence to the SDK is
  granted or implied here, and it is not redistributed as source.
- **Anyone building this app supplies the vendor SDK themselves** from their own copy of
  the vendor software.

## InfiRay AC020 SDK (Tiny2C) — proprietary, not covered by this repository's licence
- Files: `app/libs/ac020/libAC020sdk_USB_IR_UVC_1.1.5.aar`, `libcommon_1.2.0_2409191614.aar`,
  `libirutils_1.2.1.aar` (Android USB IR UVC SDK 1.1.5, 2024-10-22), as supplied by the
  module vendor; they bundle MNN, OpenCV, libyuv, libjpeg-turbo, libpng and zlib builds.
- Owner: the module vendor (InfiRay AC020 ASIC). All rights reserved by them.
- Use: `usb/Tiny2cSource.kt` streams and controls the Tiny2C through it. No licence to
  the SDK is granted or implied here.

## InfiRay IRUVC SDK (Tiny1C / Tiny1B) — proprietary, not covered by this repository's licence
- Files: `app/libs/iruvc/libusbirsdk_1.4.2_2407111936_standard.aar` (Android IRUVC SDK
  1.4.2, 2024-07-11), as supplied by the module vendor; it bundles libusb/libuvc and an
  LLVM OpenMP runtime build.
- Owner: the module vendor (InfiRay). All rights reserved by them.
- Use: `usb/Tiny1Source.kt` streams and controls the Tiny1C / Tiny1B through it. No
  licence to the SDK is granted or implied here.

## Guide Sensmart ZM11A SDK, zm04c module (MobIR 2S / 2T) — proprietary, not covered by this repository's licence
- Files: `app/libs/guide/zm04c_v2.0.24_20251114_release.aar` (from the ZM11A Android SDK
  1.5.0.6, 2025-11-14), as supplied by the module vendor; it bundles libusb and libyuv builds.
- Owner: Wuhan Guide Sensmart Technology Co., Ltd. (高德智感). All rights reserved by them.
- Use: `usb/MobirSource.kt` streams and controls the MobIR 2S / 2T (ZX05A) through it. No
  licence to the SDK is granted or implied here.

## ncnn
- Source: https://github.com/Tencent/ncnn (release 20260526, android-vulkan prebuilt)
- Copyright (c) THL A29 Limited, a Tencent company — BSD 3-Clause (see
  `android2/lib/ncnn-20260526-android-vulkan/` for the shipped headers/libs)
- Use: Vulkan inference backend for the thermal super-resolution upscaler
  (`pipeline/NcnnUpscaler.kt`, `cpp/ncnn_upscaler.cpp`). Statically linked into
  `libmagviewer_ncnn.so`; only the arm64-v8a slice is kept.

## LiteRT (Google AI Edge) and its MediaTek NPU runtime
- Source: https://github.com/google-ai-edge/LiteRT — Maven `com.google.ai.edge.litert:litert`
  and `litert-npu-runtime-mediatek`, 2.4.1
- Copyright Google LLC — Apache License 2.0 (http://www.apache.org/licenses/LICENSE-2.0)
- Use: runs the thermal super-resolution model on a MediaTek NPU when the phone has one
  (`pipeline/LiteRtSr.kt`, `pipeline/LiteRtSrProbe.kt`; android2/PLAN_NPU_SR.md). The
  shipped `libLiteRt.so`, `liblitert_jni.so`, `libLiteRtDispatch_MediaTek.so` and
  `libLiteRtCompilerPlugin_MediaTek.so` are unmodified. MediaTek's NeuroPilot libraries
  they load are the phone's own and are not shipped.
- Snapdragon builds (made with `tools/qnn_prepare.py`) also ship LiteRT's Qualcomm dispatch
  library from `litert-npu-runtime-qualcomm` 2.4.1, unmodified but packaged as
  `libqc_litert_dispatch.so` (see `pipeline/LiteRtSr.kt`); its LICENSE and
  THIRD_PARTY_NOTICE.txt go into the app's `assets/licenses/`.

## Qualcomm AI Runtime (QAIRT / QNN) — Snapdragon builds only
- Qualcomm AI Runtime Community SDK 2.52.0.261104 (https://softwarecenter.qualcomm.com)
- Copyright Qualcomm Technologies, Inc. — Qualcomm AI Stack License: distributed in object
  code only, as part of this app, not on a standalone basis; no reverse engineering.
- Use: runs the thermal super-resolution model on a Snapdragon NPU (8 Gen 2 and later).
  Shipped unmodified: `libQnnHtp.so`, `libQnnSystem.so`, `libQnnHtpV{73,75,79,81}Stub.so`
  and the DSP-side `libQnnHtpV{73,75,79,81}Skel.so`. The super-resolution models for
  Snapdragon are compiled ahead of time with this SDK, one per SoC.
- Not in this repository: `tools/qnn_prepare.py` fetches the libraries at build time into
  `app/qnn/` (git-ignored). The SDK's licence (`LICENSE.pdf`) and notices
  (`QNN_NOTICE.txt`) go into the app's `assets/licenses/`.

## Thermal super-resolution model — weights and training data
- Initialised from Real-ESRGAN's `realesr-general-x4v3` generator and
  `RealESRGAN_x4plus_netD` discriminator (https://github.com/xinntao/Real-ESRGAN,
  BSD 3-Clause, Copyright (c) 2021 Xintao Wang), remapped by `sr_train/scripts/`.
- Trained on (see `sr_train/README.md`, "Data"):
  - FLIR ADAS thermal previews, via the `jsonhash/FLIR_aligned` Hugging Face mirror —
    Teledyne FLIR's dataset terms apply.
  - CIDIS thermal train split (https://github.com/vision-cidis/CIDIS-dataset). The
    repository carries no licence file; its README asks that the dataset be cited as:
    Rafael E. Rivadeneira, Henry O. Velesaca, Angel D. Sappa, "Cross-Spectral Image
    Registration: a Comparative Study and a New Benchmark Dataset", International
    Conference on Innovations in Computational Intelligence and Computer Vision, 2024.
    (Used from the model trained on 2026-09-24 onwards.)
