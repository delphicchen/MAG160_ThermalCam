# Thermal Real-ESRGAN — training pipeline (160×120 → 640×480)

Fine-tunes a compact Real-ESRGAN for this camera and converts it to ncnn/Vulkan fp16.

Nothing here has been run yet — there is no GPU and no dataset on the machine these
files were written on. Treat the iteration counts and timings as starting points, not
measurements.

---

## Read this before you start: two corrections to the original plan

**1. "compact RRDBNet, nf≈16, 2–4 M parameters" is not self-consistent, and pretrained
init will not transfer.** Run `python scripts/count_params.py`:

| model | params | GMAC @160×120 |
|---|---|---|
| SRVGGNetCompact 64/32 (`realesr-general-x4v3`, as published) | 1.21 M | ~45 |
| SRVGGNetCompact 64/16 (first release, 3-channel) | 0.62 M | ~22 |
| SRVGGNetCompact 64/10 (**this recipe**, 1-channel) | 0.38 M | ~14 |
| SRVGGNetCompact 64/8 (v2, 1-channel) | 0.31 M | ~11 |
| RRDBNet 32/12 | ~2.5 M | ~130 |
| RRDBNet 16/6 | ~0.35 M | ~18 |
| RRDBNet 64/23 (`RealESRGAN_x4plus`) | 16.7 M | ~830 |

`nf=16` with few blocks gives ~0.35 M, not 2–4 M; reaching 2–4 M needs `nf=32, nb=12`,
which costs ~6× the compute of the compact route. And **loading pretrained weights into
any of those shapes is a no-op**: `RealESRGAN_x4plus` is RRDBNet 64/23, so every conv has
a different shape and gets skipped, and `realesr-general-x4v3` is not an RRDBNet at all —
it is an `SRVGGNetCompact`. "Allow skip mismatch" would silently leave you training from
scratch.

So the main recipe uses **SRVGGNetCompact**, which is what "compact Real-ESRGAN" actually
refers to: it is 6× cheaper than the RRDBNet route and it is what
`Real-ESRGAN-ncnn-vulkan` already ships, so the conversion path is proven. Note the
published `realesr-general-x4v3` is **num_conv=32** (1.21 M, ~45 GMAC). The first release
ran 64/16, which measured 75–92 ms per frame on the phone (Vulkan) — short of 15 fps — so
this recipe runs **64/10 with one input and one output channel** (on the phone's GPU ncnn
time follows the body: 64/16 RGB 55 ms, 64/8 grey 30 ms, so 10 convs ≈ 37 ms keeps 15 fps
while recording): the thermal field is grey,
and the RGB model only ever saw it replicated into R=G=B with the app averaging the three
outputs. `scripts/truncate_pretrained.py` remaps the weights onto the shorter network —
including the output conv, which a plain load would leave random — and folds RGB into one
channel so the grey net starts as exactly the mean of the RGB one's outputs;
`scripts/netd_single_channel.py` does the same for the discriminator's input conv. Run both
once before stage 1 (the Colab notebook does this for you). The training data path itself
stays RGB (upstream's DiffJPEG needs three channels); `thermal_arch/thermal_degradation.py`
cuts the tensors to one channel at the model boundary and feeds the VGG loss R=G=B.

Until 2026-09-24 `truncate_pretrained.py` put the output conv at index `2·num_conv` instead
of `2·num_conv + 2`: the last body pair was dropped and the output conv, landing on a slot
of the wrong shape, was skipped by the non-strict load — so the first release trained its
output layer from a random start. The ymls now load strictly, which makes that kind of
mismatch an error instead of a warning. `options/alt_rrdb_compact_x4_gan.yml` is the
RRDBNet version as originally specified, with its caveats written at the top — use it if
you want to compare.

**2. The app has no ncnn runtime yet.** Display upscaling currently runs the Anime4K
GLSL shader through GLES 3.0 (`android2/.../pipeline/Anime4kGpu.kt`). Shipping this model
means adding ncnn + Vulkan to the app and a second upscaler backend — a separate job from
everything below, which ends at a verified `.param`/`.bin`.

---

## Layout

```
sr_train/
├── colab/
│   ├── train_thermal_sr.ipynb           the Colab run (MODEL = 'full' / 'medium' / 'lite')
│   ├── train_thermal_sr_lite.ipynb      same, preset to the lite 32/10 model — Run all
│   ├── train_thermal_sr_medium.ipynb    same, preset to the medium 48/10 model — Run all
│   ├── train_thermal_sr_v5.ipynb        v5: teacher + distilled re-parameterised students
│   └── train_thermal_sr_v6.ipynb        v6: 3-frame input, synthetic bursts
├── options/
│   ├── 01_thermal_srvgg_x4_net.yml      stage 1, L1 + spectrum + gradient — the model
│   ├── 02_thermal_srvgg_x4_gan.yml      stage 2, + VGG + light GAN (optional, off)
│   └── alt_rrdb_compact_x4_gan.yml      RRDBNet 32/12 variant
├── thermal_arch/thermal_degradation.py  °C sensor view + L1FFTLoss (spectrum, gradient)
└── scripts/
    ├── prepare_thermal_dataset.py       public datasets → 480×480 HR crops + meta_info
    ├── estimate_fpn_stats.py            measure your sensor's FPN → yml amplitudes
    ├── count_params.py                  params / MACs per candidate
    ├── export_onnx.py                   checkpoint → TorchScript + ONNX + reference output
    ├── ncnn_to_pth.py                   exported ncnn SRVGG model → BasicSR checkpoint
    ├── convert_ncnn.sh                  pnnx (or onnx2ncnn) → .param/.bin → fp16
    ├── verify_ncnn.py                   PyTorch vs ncnn, with tolerance rationale
    ├── hallucination_check.py           fake-hot-spot / energy-preservation validation
    ├── rep_fold.py                      v5/v6: fold RepSRVGG ↔ SRVGGNetCompact (self-checking)
    ├── grey_teacher_init.py             v5: RealESRNet_x4plus → 1-channel teacher start
    ├── eval_psnr.py                     v5: PSNR table of several checkpoints (clean input)
    ├── eval_burst.py                    v6: PSNR on degraded bursts, single- vs multi-frame
    ├── real_sharpness.py                v6: edges / fine detail on real .mgt captures vs v5
    └── guard_eval.py                    v6: every acceptance number with the app's range guard on
```

Work inside a clone of `xinntao/Real-ESRGAN`; these files sit beside it and are
referenced by path.

## Environment

```sh
git clone https://github.com/xinntao/Real-ESRGAN && cd Real-ESRGAN
python -m venv .venv && . .venv/bin/activate
pip install torch torchvision --index-url https://download.pytorch.org/whl/cu121
pip install basicsr facexlib gfpgan opencv-python scipy tb-nightly onnx onnxsim ncnn
python setup.py develop
cp -r ../sr_train/{options,thermal_arch,scripts} .
```

Register the custom models by adding this line near the top of `realesrgan/train.py`
(BasicSR only auto-imports its own package):

```python
import os.path as osp, sys
sys.path.insert(0, osp.dirname(osp.dirname(osp.abspath(__file__))))   # repo root
import thermal_arch.thermal_degradation  # noqa: F401  — registers the two model types
```

The `sys.path` line matters: `python realesrgan/train.py` puts `realesrgan/` first on the
path, where Real-ESRGAN's own `archs` package lives — a top-level directory called `archs`
would be shadowed by it, which is why ours is `thermal_arch`.

If `basicsr` fails on `functional_tensor` (torchvision ≥ 0.17), patch the one import in
`basicsr/data/degradations.py` to `torchvision.transforms.functional`.

Pretrained weights:

```sh
wget -P experiments/pretrained_models \
  https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-general-x4v3.pth \
  https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.2.3/RealESRGAN_x4plus_netD.pth
```

### VRAM

Measured shapes, `gt_size: 256`, degradation runs on GPU:

| config | batch | peak VRAM |
|---|---|---|
| stage 1, SRVGGNetCompact | 12 | ~6 GB |
| stage 2, + UNet discriminator + VGG19 | 12 | ~11 GB |
| stage 2, batch 8 | 8 | ~8 GB |
| alt RRDBNet 32/12, stage 2 | 8 | ~14 GB |

12 GB is comfortable for the main recipe; on 8 GB drop `batch_size_per_gpu` to 8 and
`queue_size` to 120. The degradation queue also holds `queue_size` HR/LR pairs in VRAM —
that is the knob to turn first if you are close.

## Data

FLIR's own ADAS download and the PBVS challenge data both require registration. These
Hugging Face mirrors do not — each was verified public and ungated:

| source | images | size | note |
|---|---|---|---|
| `jsonhash/FLIR_aligned` | ~5.1k thermal @ **640×512** | 1.4 GB zip | FLIR ADAS aligned pairs; take only `align/JPEGImages/*_PreviewData.jpeg` |
| `vision-cidis/CIDIS-dataset` (GitHub) | 700 train + 200 val @ **640×448** | ~0.8 GB | PBVS TISR 2024/25 benchmark, grey, milder AGC than FLIR's previews. No licence file; its README asks for a citation (Rivadeneira, Velesaca, Sappa, *Cross-Spectral Image Registration: a Comparative Study and a New Benchmark Dataset*, 2024). val is kept out of training |
| `LibreYOLO/flir-camera-objects` | 13.6k @ 640×640 | ~1 GB | the same FLIR ADAS data via Roboflow, **stretched** to square — not used by default |
| `Kiuyha/hit-uav-thermal-human-detection` | 4.9k @ 640×640 | ~300 MB | drone thermal, also a Roboflow export (`.rf.`), stretched — not used by default |
| your MAG160Core captures | **validation only** | — | 160×120 is the LR side; no 4× ground truth exists for it. `scripts/mgt_to_png.py` turns the app's `.mgt` temperature captures into validation PNGs |

All of these are 8-bit and already tone-mapped by the camera (FLIR's previews heavily:
plateau AGC plus detail enhancement), while the app feeds the network a *linear* 1–99 %
stretch of temperature. 16-bit radiometric sources (FLIR ADAS direct, registration) would
match that better — the next data upgrade.

```sh
python - <<'PY'
from huggingface_hub import hf_hub_download
print(hf_hub_download('jsonhash/FLIR_aligned', 'aligned.zip', repo_type='dataset'))
PY
```

Registration-only sources (FLIR ADAS v2 direct, KAIST Multispectral, PBVS TISR) are still
worth adding if you have them — more variety is the single biggest lever on this model.

```
datasets/thermal_raw/{flir_adas_v2,kaist,pbvs_tisr}/…    # any depth
datasets/val_mag160/*.png                                 # 20 held-out real frames
                                                          #   (scripts/mgt_to_png.py *.mgt)
```

```sh
python scripts/prepare_thermal_dataset.py --raw datasets/thermal_raw --crop 480 --stride 160
```

A 640×512 source yields exactly one 480px tile at stride 360, so the stride is shortened
to overlap them; sub-directories and loose files under `--raw` are both read.

Percentile-stretches each image the way the viewer maps °C to the palette, cuts 480×480
crops, drops flat ones (`--min-std`), writes `datasets/thermal_hr/` and
`datasets/meta_info/thermal_hr.txt`. Aim for ≥ 20k crops. `use_rot` stays off in the
ymls: thermal scenes have a gravity direction (sky cold on top, ground warm), and
rotating teaches orientations the camera will not see.

## Degradation — what changed from `finetune_realesrgan_x4plus.yml`, and why

| change | reason |
|---|---|
| `blur_sigma` 0.2–3.0 → **0.2–1.5** | the fixed 6.5 mm lens is always in focus and the sensor is the resolution limit; heavy blur is a degradation this camera never produces, and training on it costs sharpness |
| `sinc_prob`, `final_sinc_prob` → **0** | sinc ringing models a photo resampling filter the thermal path does not have, and ringing halos beside a hot edge read as fake temperature |
| `gaussian_noise_prob` 0.5 → **0.3**, `poisson_scale_range` → **0.05–3.0** | microbolometer noise is dominated by signal-dependent shot/thermal noise; Poisson should lead |
| `gray_noise_prob` → **0.6** | the sensor is single-channel, so its noise is identical across the replicated R/G/B |
| `resize` stages | kept — the SDK's own scaling and our rotation do resample the frame |
| `jpeg_range` | kept but mild (50–95); the live path has no JPEG, this is only robustness |
| **+ sensor view** (`sensor_*`) | new, v3 — replaces `fpn_*` and `contrast_range`. Each crop becomes a scene of random span (0.5–40 °C, log-uniform); pixel noise, column and row stripes (equally strong — the app rotates before upscaling), a 2-D residual and gain FPN are added at a size drawn **in °C**; then input and targets get the app's 1–99 % stretch of that noisy frame. A flat scene thus shows the network what the app shows it: noise at a large share of full scale, and a flat target. The v1/v2 recipe added FPN as ≤1 % of full scale (a low-span MAG160 frame shows 2–5 %) and squeezed the input's contrast but not the target's, which taught contrast stretching (gain 1.05–1.10). Earlier FPN note: Per-column, per-row, 2-D and gain fixed-pattern noise. Without it the network sharpens residual NUC stripes into hard vertical lines — the single most visible artefact on this sensor. Rows are as strong as columns and the gain pattern takes a random axis: one model serves every mounting, and the app rotates 0/90/180/270 before upscaling, so the sensor's columns can arrive as rows |
| ~~low contrast~~ (`contrast_range`) | removed in v3 — see the sensor view |

The `sensor_*` defaults are generic ranges that already cover 38 real MAG160 frames (span
0.7–33 °C, pixel noise ≈0.1–0.2 °C, stripes up to ≈0.1 °C) with margin. To check whether a
noisier unit needs wider ones:

```sh
# ~300 frames of a still, uniform scene with no FFC in between, as an (N,H,W) .npy of °C
python scripts/estimate_fpn_stats.py captures/wall_300.npy
```

## Training

```sh
# stage 1 — L1 + spectrum + gradient: the model
python realesrgan/train.py -opt options/01_thermal_srvgg_x4_net.yml --auto_resume

# stage 2 (optional, off in the notebook) — + perceptual + light GAN, from stage 1's EMA
python realesrgan/train.py -opt options/02_thermal_srvgg_x4_gan.yml --auto_resume
```

**v4** (current): stage 1 only, **80k** iterations, loss L1 + 1.0 × spectrum L1 + 0.5 ×
Sobel-gradient L1 (about 55 / 32 / 13 % on an over-smoothed prediction), and pixel noise
drawn **log-uniformly** from 0.02–0.20 °C — the app's temporal denoise runs before the
upscaler, so most real inputs are quiet, and v3's uniform draw over-smoothed (watercolour
plateaus on fur). v3's light-GAN stage 2 sharpened edges but invented 9× the peaks of its
stage 1 on real frames (54 vs 6 per frame), so it is off; the budget it took goes to
stage 1. The notebook archives an experiment left by another recipe (`RECIPE`) instead of
letting `--auto_resume` continue it.

v3 schedule (superseded by v4 above): stage 1 **40k** iterations — the first releases
stopped at 8–10k, a warm-up that never learned to sharpen — and stage 2 **20k**. The pixel
loss is `L1FFTLoss` (L1 + 0.5 × L1 on the orthonormal spectrum), which holds edges without
a GAN's license to invent them. Stage 2 adds perceptual 0.3 and GAN 1e-2 (v2: 0.5 / 5e-2,
stock Real-ESRGAN 1.0 / 1e-1): a thermal frame has no texture to invent, and v2's heavier
GAN drew streaks and corners on real low-span frames. Both stages' last checkpoints are
exported, so the two candidates can be compared in the app.

Validation is visual and adversarial-free: every 5k checkpoint, run

```sh
python scripts/hallucination_check.py \
    --ckpt experiments/thermal_srvgg_x4_gan/models/net_g_50000.pth \
    --lr datasets/val_mag160 --out results/val_50k
```

It writes a 4-panel comparison per frame (input / bicubic / model / marked invented
peaks) and a CSV with three numbers per frame:

- **energy error** — box-average the 4× output back to 160×120 and compare with the
  input. A faithful upscaler reproduces it to well under one 8-bit level. Drift means the
  network is re-lighting the scene.
- **invented peaks** — local maxima in the output that exceed bicubic by `--delta` and
  have no corresponding maximum in the input. This is the fake-hot-spot count; watch it
  across checkpoints and stop when it starts climbing.
- **range inflation** — how far output min/max exceed the input's.
- **heat above the ground truth** (`--hr <GT folder>`, when the LR frames were made by
  downscaling frames you have) — output peaks brighter than anything in the GT within
  ±2 px by >3/6/10 % of full scale. Unlike the invented-peaks count, real detail scores 0
  here (the GT itself scores ~125 invented peaks per CIDIS frame), so with a GT this is the
  number that decides.

There is no ground truth at 4× for real frames, so these are comparisons *between
checkpoints*, not absolute scores. Pick the checkpoint where perceived sharpness stops
improving but invented peaks have not yet risen — usually well before the last iteration.

## Convert and verify

```sh
python scripts/export_onnx.py \
    --ckpt experiments/thermal_srvgg_x4_gan/models/net_g_100000.pth \
    --arch srvgg --size 160x120 --out export/thermal_x4_160x120

# pnnx → fp16 .param/.bin with the data/output blob names the app looks up
./scripts/convert_ncnn.sh export/thermal_x4_160x120 160 120 thermal_160x120

python scripts/verify_ncnn.py --ref export/thermal_x4_160x120_ref.pt \
    --param export/thermal_160x120_fp16.param --bin export/thermal_160x120_fp16.bin
python scripts/verify_ncnn.py --ref export/thermal_x4_160x120_ref.pt \
    --param export/thermal_160x120_fp16.param --bin export/thermal_160x120_fp16.bin --vulkan
```

Input shape is fixed at 160×120 on purpose: the frame size never varies, and a static
graph converts most cleanly. Export a second model at 120×160 if you upscale after
rotation. No custom ops are involved — conv, prelu, pixelshuffle and a bilinear skip are
all native to ncnn.

Tolerances (the reasoning is repeated at the top of `verify_ncnn.py`): fp32 vs PyTorch
should agree to < 1e-4 — anything more is a converted op misbehaving, not precision.
fp16 vs PyTorch should land under ~6e-3 max (≈1.5 of an 8-bit level) and 1e-3 mean: fp16
keeps ~10 mantissa bits, each accumulation rounds at ~5e-4 relative, and the error grows
with depth. Vulkan may use fp16 storage with fp32 accumulate depending on the GPU, so the
same file can be slightly more accurate on one device than another.

## Lite 32/10 and medium 48/10 — lighter models

**Status (2026-10-27):** **lite and medium are trained and bundled** in the APK
(`android2/app/src/main/assets/model-lite/` from 2.8-alpha4, `model-medium/` from 2.8) —
their READMEs have the recipe and a comparison with the full model on held-out frames (lite
−0.45 dB with the same hallucination profile; medium −0.17 dB with ~20 % more invented
peaks). A first 2026-10-26 run meant as medium came out 64 wide — the notebook from before
the merge did not know `MODEL = 'medium'` — so check the export is `…_medium48.zip` (`0=48`
in the `.param`). Nothing new is on `sr-models` (still only v1 of the Tiny2C package, the
built-in v4 weights): a bundled model needs no download.

The app (2.8+) lets the user pick **Full / Medium / Lite** under "Thermal SR model size" in
the drawer, on any camera; a size is greyed out until a model of it is installed. An imported
or downloaded package is filed under its size by the model's width (the first conv's output
channels: 64 / 48 / 32) — no naming needed — and becomes the size in use. When even the
picked size cannot keep up, the speed guard steps to the next lighter installed size before
it falls back to Anime4K.

Why lighter: on the Tiny2C the 64/10 model is the bottleneck — a tester's phone measured
`net 47 ms` of a 66 ms frame (≈15 fps against the camera's 25) — and on any phone less
compute per frame means less heat and battery. Compute per input pixel, as conv weights ×
output pixels:

| model | params | MAC / input px | GMAC @160×120 | GMAC @256×192 |
|---|---|---|---|---|
| 64/10 1-ch (full, built in) | 380 k | 378 k | 7.3 | 18.6 |
| **48/10 1-ch (medium)** | **215 k** | **215 k** | 4.1 | **10.6** |
| **32/10 1-ch (lite)** | **98 k** | **97 k** | 1.9 | **4.8** |

An ×2 model would not help: the body runs at input resolution whatever the scale, and only
the output conv shrinks (~2 % of the network).

1. Open `colab/train_thermal_sr_lite.ipynb` or `colab/train_thermal_sr_medium.ipynb` (the main
   notebook with `MODEL = 'lite'` / `'medium'` set and the restore cell skippable, so **Run all**
   goes through untouched) — from GitHub's `main`, so it is the current version. v4 is rebuilt from the app's bundled ncnn model in
   the clone (`scripts/ncnn_to_pth.py`, fp16-rounded: within 8e-4 of the v4 checkpoint), or
   taken from a `.pth` in `<root>/init/` when present, then pruned to the width with
   `truncate_pretrained.py --num-feat 32|48` — per layer the filters with the largest L1
   norm. That start is lossy (lite: PSNR ~19 dB against v4 before training) and the
   80k-iteration fine-tune recovers it, as v4's depth truncation was recovered.
2. Same recipe and sensor ranges as v4 (MAG160's — the Tiny2C's noise is not measured yet).
   `RECIPE` gets a `-lite32` / `-medium48` suffix, so a run of another size left on Drive is
   archived, not resumed.
3. Section 9 sees the checkpoint's width and exports it at 256×192 and 192×256 as
   `thermal_ncnn_L1FFT_lite32.zip` / `…_medium48.zip` (the graph has no fixed shape, so the
   app runs it on any camera). Load it with **Load SR model (.zip)…**, pick the size, and
   compare the Debug overlay's `net` time with the full model's.
4. Ship it: copy one `.param`/`.bin` pair into `android2/app/src/main/assets/model-lite/`
   (or `model-medium/`) named `thermal_160x120_fp16.*` — the graph has no fixed shape, so
   one pair serves every camera — and add the folder's `*.bin` to `.gitignore`'s exceptions.
   Or publish it for the in-app download instead (a newer lite later, or medium): lite as
   version 2 of the Tiny2C package, medium as a package of its own (`--size` only names
   the zip; use version ≥ 2 — 1 means the built-in weights, which the app never offers):

   ```sh
   python scripts/make_sr_package.py --size 256x192 --version 2 \
       export/thermal_256x192_fp16.param export/thermal_256x192_fp16.bin \
       export/thermal_192x256_fp16.param export/thermal_192x256_fp16.bin
   python scripts/make_sr_package.py --size medium48 --version 2 <the medium export's four files>
   gh release upload sr-models dist/thermal_ncnn_256x192.zip dist/thermal_ncnn_medium48.zip \
       dist/models.json --clobber
   ```

   The app offers a package to a camera whose frame size is inside the zip (these: the
   Tiny2C); on another camera, load the zip by hand — it then serves every camera.

## v5 — distillation + re-parameterisation (all three sizes)

Same app models, same ncnn graphs and frame times — better weights. A large RRDBNet 64/23
teacher (Colab only, warm-started from RealESRNet_x4plus folded to one channel) is trained on
v4's data, degradation and loss; then each student — full 64/10, medium 48/10, lite 32/10 —
starts from the app's bundled model of its size, is trained re-parameterised (3×3 + 1×1 +
identity per conv) against the GT and the teacher's output, and is folded back into a plain
SRVGGNetCompact. Plan, budget and acceptance rules: [`PLAN_V5.md`](PLAN_V5.md).

Open [`colab/train_thermal_sr_v5.ipynb`](colab/train_thermal_sr_v5.ipynb) in Colab
([direct link](https://colab.research.google.com/github/delphicchen/MAG160_ThermalCam/blob/main/sr_train/colab/train_thermal_sr_v5.ipynb)),
pick an A100, run once with `SMOKE = True`, then *Run all* for real. It ends with
`thermal_ncnn_v5.zip`, `…_v5_medium48.zip`, `…_v5_lite32.zip` for **Load SR model (.zip)…**
and a PSNR / fake-hot-spot comparison against the bundled models.

New files: `thermal_arch/thermal_v5.py` (`RepSRVGG`, `ThermalDistillModel`),
`options/03_teacher_rrdb_x4.yml`, `options/04_distill_rep_x4.yml`, `scripts/rep_fold.py`,
`scripts/grey_teacher_init.py`, `scripts/eval_psnr.py`.

## v6 — multi-frame input (all three sizes)

The same three graphs with a 3-frame first conv: the current frame and the two before it, as
the app has them (after its temporal filter and DDE, normalised by the current frame's display
range); the skip connection takes the current frame only. +0.3 % (full) to +1.2 % (lite) per
frame on the phone. Trained on synthetic bursts built on the GPU from the same HR crops —
camera drift and shake, an object moving on its own, per-frame sensor noise with a shared
fixed pattern, and the app's temporal IIR run over the burst; 75 % of the bursts also get v5's
second-order degradation (second blur, resizes, two noise stages: without it v6 came out softer
than v5 on real MAG160 frames) — warm-started from the bundled
v5 of each size (saved in `models/v5/` since v6 replaced it in the app) with the new frames' weights at zero. v5's RRDB teacher sees the current frame
at half the GT's weight: without it v6 puts heat where the scene has none. Short runs, one stop
per size (`STOP` in the notebook). The notebook needs v5's teacher checkpoint (same Drive root as
the v5 run, or `<root>/teacher_v5/`). Plan and acceptance rules: [`PLAN_V6.md`](PLAN_V6.md).

Open [`colab/train_thermal_sr_v6.ipynb`](colab/train_thermal_sr_v6.ipynb) in Colab
([direct link](https://colab.research.google.com/github/delphicchen/MAG160_ThermalCam/blob/main/sr_train/colab/train_thermal_sr_v6.ipynb)),
`SMOKE = True` once, then *Run all*. It ends with `thermal_ncnn_v6.zip`, `…_v6_medium48.zip`,
`…_v6_lite32.zip` (input blob `frames`: needs a MagViewer with multi-frame support) and a
PSNR table on degraded bursts, still and handheld, against v5 (`scripts/eval_burst.py` — unlike
`eval_psnr.py`'s clean input, where every trained model loses to bicubic).

New files: `thermal_arch/thermal_v6.py` (`RepSRVGGBurst`, `SRVGGBurst`, `synth_burst`,
`ThermalBurstModel`), `options/05_burst_rep_x4.yml`, `scripts/eval_burst.py`,
`scripts/real_sharpness.py`, `scripts/guard_eval.py`; `rep_fold.py
--burst [--init --frames N]`, `export_onnx.py --arch burst`.

## Time estimates (single RTX 3090-class GPU)

| step | wall time |
|---|---|
| download FLIR ADAS v2 + KAIST + PBVS | 2–6 h, mostly bandwidth (~60 GB) |
| `prepare_thermal_dataset.py` over ~40k source images | 20–40 min |
| `estimate_fpn_stats.py` | seconds, once you have the capture |
| stage 1, 10k iter @ batch 12 | ~1.5 h |
| stage 2, 100k iter @ batch 12 | ~24–30 h (the VGG and the discriminator dominate) |
| `alt` RRDBNet from scratch, 400k iter | ~6–8 days — the reason it is the alternative |
| export + convert | < 5 min |
| verify + hallucination check on 20 frames | < 2 min |

A useful first pass: stage 1 plus 20k iterations of stage 2 (~6 h) is enough to see
whether the FPN handling works and whether invented peaks stay near zero. Only commit to
the full 100k after that.
