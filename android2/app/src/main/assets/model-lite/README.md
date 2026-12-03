The bundled **lite** thermal SR model, **v6** (3 frames). The v5 it replaced is saved in
`sr_train/models/v5/model-lite/`.

    thermal_160x120_fp16 (the 256×192 export; the graph has no fixed input shape)

SRVGGNetCompact 32/10 with a 3-frame first conv: the current field and the two before it, input blob
`frames` (the app reads the frame count from the `.param`; `NcnnUpscaler.ncnnParamFrames`).
The skip connection takes the current frame only. An imported lite model (`files/model-lite/`)
overrides this one.

Bundled 2026-12-04, MagViewer 2.13.1 (`sr_train/PLAN_V6.md`, "v6b"): warm start = v5 lite
widened to 3 frames, trained on synthetic bursts against GT and v5's RRDB teacher (current
frame, weight 0.5); 75 % of the bursts go through v5's second-order degradation (second blur,
resizes, two noise stages), the rest through the plain 4× down. 1k iterations.
2.13's v6 had only the plain 4× down. It came out ~6 % softer than v5 at strong edges on real
MAG160 frames, with ~20 % less fine detail. Package `thermal_ncnn_v6_lite32.zip`; sha256 fce497ff… (.param) /
c7d4d514… (.bin).

v5 → v6 on the 200 CIDIS val frames (PSNR on degraded bursts; heat above the ground truth =
output peaks over the GT's ±2 px max by 6 % / 10 % of full scale, per frame), and on real
MAG160 frames (edge contrast at v5's strongest 5 % gradients, fine detail; v5 = 1):

| still | handheld | B@6 % | B@10 % | real edges | real detail |
|---|---|---|---|---|---|
| 28.00 → **28.41** dB | 27.35 → **27.68** dB | 5.49 → 4.68 | 0.59 → 0.49 | 0.994 | 0.99 |
