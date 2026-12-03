Drop a trained thermal SR model here to ship it inside the APK:

    thermal_120x160_fp16.param   thermal_120x160_fp16.bin    (portrait, rotate 90/270)
    thermal_160x120_fp16.param   thermal_160x120_fp16.bin    (rotate 0/180)

Produced by sr_train/ (see sr_train/README.md and docs/THERMAL_SR_MODEL.md). The app
works without them — the Thermal SR upscaler simply reports that no model is installed
and falls back to Anime4K. A model in the app's external files dir overrides a bundled
one, which is how to test a new model without rebuilding: in the drawer, **Load SR model
(.zip)…** imports a package — a zip of the `thermal_<w>x<h>_fp16.param/.bin` files, as the
Colab export produces — and **Use built-in** removes it again. `adb push` into
`Android/data/com.magnity.viewer/files/model/` still works too. The app reads from the
`.param` whether a model is 1-channel (the v2 recipe) or 3-channel (this first release).

The bundled **full** thermal SR model, **v6** (3 frames). The v5 it replaced is saved in
`sr_train/models/v5/model/`.

    thermal_160x120_fp16 / thermal_120x160_fp16 (byte-identical)

SRVGGNetCompact 64/10 with a 3-frame first conv: the current field and the two before it, input blob
`frames` (the app reads the frame count from the `.param`; `NcnnUpscaler.ncnnParamFrames`).
The skip connection takes the current frame only. An imported full model (`files/model/`)
overrides this one.

Bundled 2026-12-04, MagViewer 2.13.1 (`sr_train/PLAN_V6.md`, "v6b"): warm start = v5 full
widened to 3 frames, trained on synthetic bursts against GT and v5's RRDB teacher (current
frame, weight 0.5); 75 % of the bursts go through v5's second-order degradation (second blur,
resizes, two noise stages), the rest through the plain 4× down. 1.5k iterations.
2.13's v6 had only the plain 4× down. It came out ~6 % softer than v5 at strong edges on real
MAG160 frames, with ~20 % less fine detail. Package `thermal_ncnn_v6.zip`; sha256 944b21fe… (.param) /
3b8733d4… (.bin).

v5 → v6 on the 200 CIDIS val frames (PSNR on degraded bursts; heat above the ground truth =
output peaks over the GT's ±2 px max by 6 % / 10 % of full scale, per frame), and on real
MAG160 frames (edge contrast at v5's strongest 5 % gradients, fine detail; v5 = 1):

| still | handheld | B@6 % | B@10 % | real edges | real detail |
|---|---|---|---|---|---|
| 28.44 → **29.08** dB | 27.73 → **28.23** dB | 6.84 → 5.74 | 0.97 → 0.55 | 0.999 | 0.98 |
