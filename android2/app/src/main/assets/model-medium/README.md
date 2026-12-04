The bundled **medium** thermal SR model, **v6** (3 frames). The v5 it replaced is saved in
`sr_train/models/v5/model-medium/`.

    thermal_160x120_fp16 (the 256×192 export; the graph has no fixed input shape)

SRVGGNetCompact 48/10 with a 3-frame first conv: the current field and the two before it, input blob
`frames` (the app reads the frame count from the `.param`; `NcnnUpscaler.ncnnParamFrames`).
The skip connection takes the current frame only. An imported medium model (`files/model-medium/`)
overrides this one.

Bundled 2026-12-04, MagViewer 2.13.2 (`sr_train/PLAN_V6.md`, "v6b + range guard"): warm start =
v5 medium widened to 3 frames, trained on synthetic bursts against GT and v5's RRDB teacher
(current frame, weight 0.5); every burst goes through v5's second-order degradation (second blur
always on, resizes, two noise stages). 5k iterations (v6b round 1, `medium_b10_5000`). On its own
it draws more heat above the ground truth than v5, which kept it out of 2.13.1; the app's range
guard (`ncnn_upscaler.cpp`: each output pixel clamped to its 3×3 input neighbourhood's min / max
± 1 % of the colour bar) removes that, so the numbers below are with the guard, as the app runs
it. 2.13.1's model (75 % second-order, `PLAN_V6.md`) scored higher PSNR but only v5-level edges.
Package `thermal_ncnn_v6_medium48.zip`; sha256 03a4eb3c… (.param) / 2bd4aa1f… (.bin).

v5 (no guard) → v6 on the 200 CIDIS val frames (PSNR on degraded bursts; heat above the ground
truth = output peaks over the GT's ±2 px max by 6 % / 10 % of full scale, per frame), and on real
MAG160 frames (edge contrast at v5's strongest 5 % gradients, fine detail; v5 = 1):

| still | handheld | B@6 % | B@10 % | real edges | real detail |
|---|---|---|---|---|---|
| 28.23 → **28.46** dB | 27.56 → **27.75** dB | 6.29 → 0.57 | 0.72 → 0.04 | 1.017 | 1.05 |
