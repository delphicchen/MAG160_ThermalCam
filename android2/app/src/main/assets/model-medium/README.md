The bundled **medium** thermal SR model, **v6** (3 frames). The v5 it replaced is saved in
`sr_train/models/v5/model-medium/`.

    thermal_160x120_fp16 (the 256×192 export; the graph has no fixed input shape)

SRVGGNetCompact 48/10 with a 3-frame first conv: the current field and the two before it, input blob
`frames` (the app reads the frame count from the `.param`; `NcnnUpscaler.ncnnParamFrames`).
The skip connection takes the current frame only. An imported medium model (`files/model-medium/`)
overrides this one.

Bundled 2026-12-03 (`sr_train/PLAN_V6.md`): warm start = v5 medium widened to 3 frames, trained
on synthetic bursts against GT and v5's RRDB teacher (current frame, weight 0.5), 4k iterations
— the last checkpoint that clearly puts less heat above the ground truth than v5. Package
`thermal_ncnn_v6_medium48.zip`; sha256 03a4eb3c… (.param) / 8439f692… (.bin).

v5 → v6 on the 200 CIDIS val frames (PSNR on degraded bursts; heat above the ground truth =
output peaks over the GT's ±2 px max by 6 % / 10 % of full scale, per frame):

| still | handheld | B@6 % | B@10 % |
|---|---|---|---|
| 28.23 → **29.58** dB | 27.56 → **28.62** dB | 6.29 → 5.75 | 0.72 → 0.52 |

Not yet checked on real MAG160 / Tiny frames.
