Drop a trained thermal SR model here to ship it inside the APK:

    thermal_160x120_fp16.param   thermal_160x120_fp16.bin

One copy is enough: the exported graph has no fixed input size, and `NcnnUpscaler.assetFor`
runs the 160×120 file for every frame size and orientation (120×160 portrait, 256×192, …).
A size-specific `thermal_<w>x<h>_fp16` here still takes precedence for that size.

Produced by sr_train/ (see sr_train/README.md and docs/THERMAL_SR_MODEL.md). The app
works without them — the Thermal SR upscaler simply reports that no model is installed
and falls back to Anime4K. A model in the app's external files dir overrides a bundled
one, which is how to test a new model without rebuilding: in the drawer, **Load SR model
(.zip)…** imports a package — a zip of the `thermal_<w>x<h>_fp16.param/.bin` files, as the
Colab export produces — and **Use built-in** removes it again. `adb push` into
`Android/data/io.github.delphicchen.openthermal/files/model/` still works too. The app reads from the
`.param` whether a model is 1-channel (the v2 recipe) or 3-channel (this first release).

The bundled **full** thermal SR model, **v6** (3 frames). The v5 it replaced is saved in
`sr_train/models/v5/model/`.

    thermal_160x120_fp16 (the byte-identical 120x160 copy was dropped in 2.15)

SRVGGNetCompact 64/10 with a 3-frame first conv: the current field and the two before it, input blob
`frames` (the app reads the frame count from the `.param`; `NcnnUpscaler.ncnnParamFrames`).
The skip connection takes the current frame only. An imported full model (`files/model/`)
overrides this one.

Bundled 2026-12-04, MagViewer 2.13.2 (`sr_train/PLAN_V6.md`, "v6b + range guard"): warm start =
v5 full widened to 3 frames, trained on synthetic bursts against GT and v5's RRDB teacher
(current frame, weight 0.5); every burst goes through v5's second-order degradation (second blur
always on, resizes, two noise stages). 5k iterations (v6b round 1, `full_b10_5000`). On its own
it draws more heat above the ground truth than v5, which kept it out of 2.13.1; the app's range
guard (`ncnn_upscaler.cpp`: each output pixel clamped to its 3×3 input neighbourhood's min / max
± 1 % of the colour bar) removes that, so the numbers below are with the guard, as the app runs
it. 2.13.1's model (75 % second-order, `PLAN_V6.md`) scored higher PSNR but only v5-level edges.
Package `thermal_ncnn_v6.zip`; sha256 944b21fe… (.param) / 805860c8… (.bin).

v5 (no guard) → v6 on the 200 CIDIS val frames (PSNR on degraded bursts; heat above the ground
truth = output peaks over the GT's ±2 px max by 6 % / 10 % of full scale, per frame), and on real
MAG160 frames (edge contrast at v5's strongest 5 % gradients, fine detail; v5 = 1):

| still | handheld | B@6 % | B@10 % | real edges | real detail |
|---|---|---|---|---|---|
| 28.44 → **28.68** dB | 27.73 → **27.92** dB | 6.87 → 0.53 | 0.97 → 0.02 | 1.023 | 1.07 |
