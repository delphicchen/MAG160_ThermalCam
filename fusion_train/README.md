# fusion_train — visible-guided thermal SR for wide-mode fusion

The thermal image as a colouring template on the phone's visible image: one network that undoes
the residual misregistration between the two cameras, snaps the thermal to the visible contours
and upscales it ×4. Its output is a thermal display field on the visible grid (plus coverage),
so the app colours it with the palette as before — temperature readouts are untouched.
Plan and results: `../android2/PLAN_WIDE_COLORIZE.md`.

```
guided/
  sources.py        the aligned RGB-thermal datasets (FLIR_aligned, LLVIP, M3FD, CIDIS, MSRS)
  synth.py          training triples: random sensor misregistration, optics + °C sensor view
                    (as sr_train v6), the app's display stretch, the phone's visible problems
  model.py          GuidedSR (flow pyramid with warps on the small grids, SRVGG-like body)
  losses.py         masked L1 + spectrum, flow supervision, texture-copy hinge
scripts/
  survey_pairs.py   C0: pair counts, alignment check, contact sheets (Colab)
  prepare_pairs.py  download + pack pairs as grey uint8 .npy at 640 px width
  train_guided.py   training, resumable (latest.pth), validation vs "no correction" / "oracle"
  export_guided.py  pnnx → ncnn at a fixed field size, checked against PyTorch
  export_check.py   C0: the same check on a demo network, with MAC counts
  render_wide.py    the app's wide view re-created from fusion dumps (before/after images)
```

## Run

Locally (CPU, a handful of pairs — catches shape and plumbing bugs):

```sh
python scripts/prepare_pairs.py --out pairs_mini --sets cidis --cidis-dir <dir with thermal/<split>, visible/<split>>
python scripts/train_guided.py --pairs pairs_mini --out exp_smoke --iters 30 --batch 2 --workers 2 --val-n 8
python scripts/export_guided.py --ckpt exp_smoke/ema_0000030.pth
```

On Colab (GPU): pack this folder, upload, then run detached and poll —
`prepare_pairs.py --out /content/pairs` (≈ 12 GB of downloads), then
`train_guided.py --pairs /content/pairs --out /content/exp/guided_v1`. Copy `latest.pth` back
regularly: a lost VM resumes from it.

## Numbers so far (2026-12-07)

- GuidedSR 48/8: 529 k parameters, 6.26 GMAC at 160×120 ≈ 40 ms on the user's phone (SR full:
  7.3 GMAC = 47 ms). ncnn export matches PyTorch to 1.1e-4; GridSample runs on ncnn's CPU path.
- Synthetic check: moving the sensor field by the true flow keeps PSNR at ~24.4 dB for shifts of
  0–20 field px, without correction it falls from 19 to 10 dB.

## Data and licences

| set | pairs | terms |
|---|---|---|
| CIDIS (vision-cidis/CIDIS-dataset) | 1000 | cite Rivadeneira et al. 2024 |
| FLIR_aligned (HF jsonhash/FLIR_aligned) | 5142 | FLIR ADAS dataset terms |
| LLVIP (HF jsonhash/LLVIP) | 15488 | non-commercial use (LLVIP licence) |
| M3FD (HF junyinz/M3FD; TarDAL) | 4200 | cite Liu et al. 2022 |
| MSRS (Linfeng-Tang/MSRS) | 1444 | cite Tang et al. |

The app is non-commercial (`../LICENSE`); weights trained on these must be credited in
`THIRD_PARTY_NOTICES.md` when they ship.
