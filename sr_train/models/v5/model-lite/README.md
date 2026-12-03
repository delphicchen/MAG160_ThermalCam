> **Saved copy (2026-12-03).** The v5 model MagViewer bundled in 2.10–2.12.1, moved here when
> v6 (3 frames) replaced it in `android2/app/src/main/assets/model-lite/`. The v6 notebook warm-starts
> from these files and compares v6 against them. Below: the README as it was in the app.

The bundled **lite** thermal SR model — "Thermal SR model size → Lite" in the drawer.

    thermal_160x120_fp16.param   thermal_160x120_fp16.bin

One pair serves every camera: the exported graph has no fixed input shape (the 256×192 and
192×256 exports of this model are byte-identical), and the app falls back to the 160×120
file when no file matches the frame size. The size is read from the `.param` (first
Convolution `0=32`), not from this folder's name. A lite model imported in the drawer
(`files/model-lite/`) overrides this one; see `../model/README.md` and
`docs/THERMAL_SR_MODEL.md`.

Bundled now (2026-11-14): **v5** — the same SRVGGNetCompact 32/10 graph (the `.param` is
byte-identical to v4's), new weights: trained re-parameterised (3×3 + 1×1 + identity, folded
back) and distilled from an RRDBNet 64/23 teacher, 60k iterations from the v4 weights, L1 +
FFT spectrum + gradient against GT and teacher, no GAN (`sr_train/PLAN_V5.md`,
`train_thermal_sr_v5.ipynb`). Package `thermal_ncnn_v5_lite32.zip`.

v4 → v5, both rebuilt from their ncnn fp16 files (PyTorch CPU): PSNR 30.10 → **30.22 dB** on
the 200 CIDIS val frames (clean 4× area-down — ranks models only); invented peaks / frame
23.3 → **19.0** on 20 of them. Not yet checked on real MAG160 / Tiny frames.

The v4 model it replaces — 2026-10-26: SRVGGNetCompact **32/10**, 1-channel (°C sensor view), Colab
`train_thermal_sr_lite.ipynb` — recipe v4 (`v4-l1-fft1-grad05-noiselog-lite32`): warm start
= the bundled v4 64/10 pruned to 32 channels (largest-L1 filters), then 80k iterations of
L1 + FFT spectrum + gradient loss, log-uniform sensor noise, no GAN; converted with pnnx
fp16. Package `thermal_ncnn_L1FFT_lite32.zip`, files sha256 `8cf0374f…` (.param) /
`59288cfb…` (.bin).

Checked against the bundled full 64/10 on the 200 held-out CIDIS thermal val frames
(160×112 → 640×448, ncnn CPU, the app's 0..1 one-channel input):

| | full 64/10 | lite 32/10 |
|---|---|---|
| PSNR vs ground truth | 30.10 dB | 29.65 dB |
| lite vs full output | — | 37.0 dB |
| energy error (8-bit levels) | 3.01 | 3.33 |
| invented peaks / frame (clean · σ 0.01 input) | 32.8 · 22.0 | 35.8 · 22.7 |
| CPU net time (4 threads, x86) | ~32 ms | ~21 ms |

(Corrected 2026-10-26: the first run of the comparison script handed ncnn a temporary numpy
buffer, which made some frames' input garbage; these are the reproducible numbers.)

So: a slightly softer copy of the full model with the same hallucination profile. On a
phone GPU the speed-up should be larger than on CPU (¼ of the convolution work); measure it
with the Debug overlay's `net` time. Not yet checked on real MAG160 / Tiny2C frames.
