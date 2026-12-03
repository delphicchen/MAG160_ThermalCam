The bundled **lite** thermal SR model, **v6** (3 frames). The v5 it replaced is saved in
`sr_train/models/v5/model-lite/`.

    thermal_160x120_fp16 (the 256×192 export; the graph has no fixed input shape)

SRVGGNetCompact 32/10 with a 3-frame first conv: the current field and the two before it, input blob
`frames` (the app reads the frame count from the `.param`; `NcnnUpscaler.ncnnParamFrames`).
The skip connection takes the current frame only. An imported lite model (`files/model-lite/`)
overrides this one.

Bundled 2026-12-03 (`sr_train/PLAN_V6.md`): warm start = v5 lite widened to 3 frames, trained
on synthetic bursts against GT and v5's RRDB teacher (current frame, weight 0.5), 4k iterations
— the last checkpoint that clearly puts less heat above the ground truth than v5. Package
`thermal_ncnn_v6_lite32.zip`; sha256 fce497ff… (.param) / 0b69d462… (.bin).

v5 → v6 on the 200 CIDIS val frames (PSNR on degraded bursts; heat above the ground truth =
output peaks over the GT's ±2 px max by 6 % / 10 % of full scale, per frame):

| still | handheld | B@6 % | B@10 % |
|---|---|---|---|
| 28.00 → **29.38** dB | 27.35 → **28.43** dB | 5.48 → 4.97 | 0.59 → 0.42 |

Not yet checked on real MAG160 / Tiny frames.
