#!/usr/bin/env python3
"""PSNR of single-frame and multi-frame (v6) models on *degraded* synthetic bursts — the
input the app actually gives them (sr_train/PLAN_V6.md).

eval_psnr.py scores clean 4× area-downsampled frames, where every trained model loses to
bicubic (it was trained to remove noise that is not there), so it can rank checkpoints but
cannot say whether one helps. Here each held-out HR frame becomes a burst through the
training pipeline itself (`thermal_v6.synth_burst`: optics blur, 4× down, °C sensor noise
and fixed pattern, the app's temporal IIR, the current frame's display stretch), with a
fixed seed per frame, so every model sees the same inputs and reruns give the same table.

Two regimes, each on every frame:
  still     tripod: no camera motion (the IIR has averaged the static scene)
  handheld  drift 0.3–3 px/frame with jitter, sometimes an object moving on its own

    python scripts/eval_burst.py --hr /content/cidis/dataset/thermal/val \\
        --model v5_full=srvgg:experiments/pretrained_models/thermal_v5_full_from_ncnn.pth \\
        --model v6_full=burst:export/v6_full_folded.pth --csv results/v6_psnr.csv

srvgg models get the current frame (what the app feeds them today), burst models the
current frame and the ones before it; bicubic of the current frame is the floor.

`--chain plain` (default; the numbers in PLAN_V6.md and the asset READMEs): optics blur and
the plain 4× down. `--chain second_order`: v5's heavier chain (`second_order` in the yml) on
every burst — the v6b acceptance asks for both.
"""
import argparse
import csv
import pathlib
import sys

import cv2
import numpy as np
import torch
import yaml

ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / 'scripts'))
from rep_fold import PlainSRVGG, load as load_sd, shape_of  # noqa: E402
from thermal_arch.thermal_v6 import SRVGGBurst, synth_burst  # noqa: E402

REGIMES = {
    'still': dict(static_prob=1.0, object_prob=0.0),
    'handheld': dict(static_prob=0.0, speed_px=[0.3, 3.0], object_prob=0.3),
}


def load(spec: str, dev):
    arch, path = spec.split(':', 1)
    sd = load_sd(path, None)
    shape = shape_of(sd, rep=False)
    if arch == 'burst':
        net = SRVGGBurst(**shape)
    elif arch == 'srvgg':
        net = PlainSRVGG(**shape)
    else:
        raise SystemExit(f'unknown arch {arch} (srvgg or burst)')
    net.load_state_dict(sd, strict=True)
    return net.eval().to(dev), arch, shape['num_in_ch']


def gauss_kernel(sigma: float, size: int = 21) -> torch.Tensor:
    ax = torch.arange(size, dtype=torch.float32) - size // 2
    g = torch.exp(-ax ** 2 / (2 * sigma * sigma))
    k = g[:, None] * g[None, :]
    return k / k.sum()


def psnr(a: torch.Tensor, b: torch.Tensor) -> float:
    mse = float(((a - b) ** 2).mean())
    return 99.0 if mse == 0 else 10 * np.log10(1.0 / mse)


@torch.no_grad()
def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--hr', required=True, help='folder of HR grey frames (bmp/png/jpg)')
    ap.add_argument('--model', action='append', default=[], help='name=srvgg|burst:checkpoint')
    ap.add_argument('--opt', default=str(ROOT / 'options/05_burst_rep_x4.yml'),
                    help='yml whose burst / sensor settings define the degradation')
    ap.add_argument('--limit', type=int, default=200)
    ap.add_argument('--seed', type=int, default=0)
    ap.add_argument('--chain', choices=('plain', 'second_order'), default='plain',
                    help='degradation after the optics blur (see the docstring)')
    ap.add_argument('--csv', default=None)
    a = ap.parse_args()

    files = sorted(p for p in pathlib.Path(a.hr).iterdir()
                   if p.suffix.lower() in ('.bmp', '.png', '.jpg', '.jpeg'))[:a.limit]
    if not files:
        print('no frames in', a.hr)
        return 1
    dev = torch.device('cuda' if torch.cuda.is_available() else 'cpu')
    models = {}
    for m in a.model:
        name, spec = m.split('=', 1)
        models[name] = load(spec, dev)
    frames = max([c for _, arch, c in models.values() if arch == 'burst'] + [1])
    base = yaml.safe_load(open(a.opt))

    names = ['bicubic', *models]
    scores = {r: {k: [] for k in names} for r in REGIMES}
    for i, f in enumerate(files):
        hr = cv2.imread(str(f), cv2.IMREAD_GRAYSCALE)
        h, w = (hr.shape[0] // 4) * 4, (hr.shape[1] // 4) * 4
        hr = torch.from_numpy(hr[:h, :w].astype(np.float32) / 255.0)[None, None].to(dev)
        for r, (regime, over) in enumerate(REGIMES.items()):
            g = torch.Generator(device=dev).manual_seed(a.seed * 1_000_003 + i * 7 + r)
            sigma = 0.3 + 0.9 * float(torch.rand((1,), generator=g, device=dev))
            opt = dict(base)
            opt['second_order'] = ({'enabled': False} if a.chain == 'plain' else
                                   dict(base.get('second_order') or {}, enabled=True, prob=1.0))
            opt['burst'] = dict(base.get('burst', {}), frames=frames, dup_prob=0.0,
                                cut_prob=0.0, **over)
            k2 = None
            if a.chain == 'second_order':                           # the heavy chain's blur 2
                k2 = gauss_kernel(0.2 + 0.8 * float(torch.rand((1,), generator=g, device=dev)), 11)[None].to(dev)
            lq, gt = synth_burst(hr, gauss_kernel(sigma)[None].to(dev), opt, gen=g, kernel2=k2)
            cur = lq[:, :1]
            up = torch.nn.functional.interpolate(cur, scale_factor=4, mode='bicubic',
                                                 align_corners=False).clamp(0, 1)
            scores[regime]['bicubic'].append(psnr(up, gt))
            for name, (net, arch, in_ch) in models.items():
                x = lq[:, :in_ch] if arch == 'burst' else cur.repeat(1, in_ch, 1, 1)
                y = net(x).clamp(0, 1).mean(1, keepdim=True)
                scores[regime][name].append(psnr(y, gt))

    print(f'{len(files)} frames from {a.hr}, degradation from {a.opt} ({a.chain} chain)')
    rows = []
    for regime, sc in scores.items():
        b = np.mean(sc['bicubic'])
        print(f'\n  {regime}')
        for name in names:
            v = np.mean(sc[name])
            print(f'    {name:14s} {v:6.2f} dB   ({v - b:+.2f} vs bicubic)')
            rows.append([regime, name, f'{v:.3f}', len(sc[name])])
    if a.csv:
        pathlib.Path(a.csv).parent.mkdir(parents=True, exist_ok=True)
        with open(a.csv, 'w', newline='') as fh:
            wr = csv.writer(fh)
            wr.writerow(['regime', 'model', 'psnr_db', 'frames'])
            wr.writerows(rows)
    return 0


if __name__ == '__main__':
    sys.exit(main())
