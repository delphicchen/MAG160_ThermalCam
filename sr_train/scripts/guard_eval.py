#!/usr/bin/env python3
"""The acceptance numbers with the app's range guard (MagViewer 2.13.2, `ncnn_upscaler.cpp`):
every output pixel clamped to [min, max] of the current frame's 3×3 input neighbourhood,
bilinearly upsampled, ± margin — the net may sharpen an edge but cannot draw heat hotter or
colder than what the sensor read around it. The app runs `b01`; `guard()` below is the Python
reference of its C++. Each model × guard variant is scored the way PLAN_V6 accepts a model:

  PSNR      eval_burst.py's degraded bursts, plain + second-order chain, still + handheld
            (same seeds, so the unguarded numbers match the round tables)
  B6 / B10  hallucination_check.py's gt_peaks_6 / _10 on all 200 CIDIS val frames
  edge / hf real_sharpness.py's ratios on the real MAG160 frames, vs unguarded v5 of the size

usage: guard_eval.py --models models.json --hr CIDIS/val [--real dir] --out dir
models.json: [[name, arch, path, size], ...]; the size's reference is the one named v5_<size>.
Writes <out>/guard.csv and <out>/summary.txt (P: PSNR and fake heat pass vs unguarded v5;
E / e: real-frame edges ≥ 1.0 / ≥ 0.99 of v5). Without --real the edge columns are nan.
"""
import argparse, collections, csv, json, pathlib, sys, time

import cv2
import numpy as np
import torch
import yaml
from torch.nn import functional as F

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from eval_burst import REGIMES, ROOT, gauss_kernel, load, psnr  # noqa: E402
from hallucination_check import _read_grey, gt_peaks  # noqa: E402
from real_sharpness import grad, read_fields  # noqa: E402
from thermal_arch.thermal_v6 import synth_burst  # noqa: E402

# name: (how the 3×3 min/max reaches the 4× grid, margin in display units 0..1)
GUARDS = {'none': None, 'n0': ('nearest', 0.0), 'b0': ('bilinear', 0.0),
          'b01': ('bilinear', 0.01), 'b02': ('bilinear', 0.02)}


def guard(y, cur, g):
    """y (b, C, 4h, 4w) net output; cur (b, 1, h, w) the current input frame."""
    if g is None:
        return y
    mode, m = g
    mx = F.max_pool2d(cur, 3, 1, 1)
    mn = -F.max_pool2d(-cur, 3, 1, 1)
    kw = {} if mode == 'nearest' else {'align_corners': False}
    hi = F.interpolate(mx, scale_factor=4, mode=mode, **kw) + m
    lo = F.interpolate(mn, scale_factor=4, mode=mode, **kw) - m
    return torch.maximum(torch.minimum(y, hi), lo)


def status(p, s):
    if not p:
        return
    with open(p, 'a') as f:
        f.write(time.strftime('%H:%M ') + s + '\n')


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument('--models', required=True)
    ap.add_argument('--hr', required=True)
    ap.add_argument('--real', default=None, help='folder of .mgt / .npy captures (no GT)')
    ap.add_argument('--out', required=True)
    ap.add_argument('--status', default=None, help='append progress lines here (Colab polling)')
    ap.add_argument('--save-real', action='store_true',
                    help='also save the full-size outputs on the real frames (real_full.npz)')
    ap.add_argument('--limit', type=int, default=200)
    a = ap.parse_args()
    out = pathlib.Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    dev = torch.device('cuda' if torch.cuda.is_available() else 'cpu')

    spec = json.load(open(a.models))
    nets, size_of = {}, {}
    for name, arch, path, size in spec:
        nets[name] = load(f'{arch}:{path}', dev)
        size_of[name] = size
    status(a.status, f'loaded {len(nets)} models on {dev}')
    base = yaml.safe_load(open(ROOT / 'options/05_burst_rep_x4.yml'))
    files = sorted(p for p in pathlib.Path(a.hr).iterdir()
                   if p.suffix.lower() in ('.bmp', '.png', '.jpg', '.jpeg'))[:a.limit]
    acc = collections.defaultdict(list)

    # ---- 1. PSNR on degraded bursts (eval_burst.py, both chains) ----------------------------
    with torch.no_grad():
        for i, f in enumerate(files):
            hr8 = cv2.imread(str(f), cv2.IMREAD_GRAYSCALE)
            h, w = (hr8.shape[0] // 4) * 4, (hr8.shape[1] // 4) * 4
            hr = torch.from_numpy(hr8[:h, :w].astype(np.float32) / 255.0)[None, None].to(dev)
            for chain in ('plain', 'second_order'):
                for r, (regime, over) in enumerate(REGIMES.items()):
                    g = torch.Generator(device=dev).manual_seed(i * 7 + r)
                    sigma = 0.3 + 0.9 * float(torch.rand((1,), generator=g, device=dev))
                    opt = dict(base)
                    opt['second_order'] = ({'enabled': False} if chain == 'plain' else
                                           dict(base.get('second_order') or {}, enabled=True, prob=1.0))
                    opt['burst'] = dict(base.get('burst', {}), frames=3, dup_prob=0.0,
                                        cut_prob=0.0, **over)
                    k2 = None
                    if chain == 'second_order':
                        k2 = gauss_kernel(0.2 + 0.8 * float(torch.rand((1,), generator=g, device=dev)),
                                          11)[None].to(dev)
                    lq, gt = synth_burst(hr, gauss_kernel(sigma)[None].to(dev), opt, gen=g, kernel2=k2)
                    cur = lq[:, :1]
                    for name, (net, arch, in_ch) in nets.items():
                        x = lq[:, :in_ch] if arch == 'burst' else cur.repeat(1, in_ch, 1, 1)
                        y0 = net(x)
                        for gn, gv in GUARDS.items():
                            y = guard(y0, cur, gv).clamp(0, 1).mean(1, keepdim=True)
                            acc[(name, gn, f'{chain}_{regime}')].append(psnr(y, gt))
            if i % 20 == 19:
                status(a.status, f'psnr {i + 1}/{len(files)}')

        # ---- 2. GT fake heat (hallucination_check.py, area-down LR) -------------------------
        for i, f in enumerate(files):
            g8 = cv2.imread(str(f), cv2.IMREAD_GRAYSCALE)
            lr8 = cv2.resize(g8, (g8.shape[1] // 4, g8.shape[0] // 4), interpolation=cv2.INTER_AREA)
            img = lr8.astype(np.float32)
            lo, hi = np.percentile(img, [1, 99])
            lr = np.clip((img - lo) / max(hi - lo, 1e-6), 0, 1)
            hh, ww = lr.shape
            gt = np.clip((_read_grey(f)[:hh * 4, :ww * 4] - lo) / max(hi - lo, 1e-6), 0, 1)
            cur = torch.from_numpy(lr)[None, None].float().to(dev)
            for name, (net, arch, in_ch) in nets.items():
                y0 = net(cur.repeat(1, in_ch, 1, 1))
                for gn, gv in GUARDS.items():
                    y = guard(y0, cur, gv)[0].clamp(0, 1).mean(0).cpu().numpy()
                    r = gt_peaks(y, gt, 7)
                    acc[(name, gn, 'B6')].append(r['gt_peaks_6'])
                    acc[(name, gn, 'B10')].append(r['gt_peaks_10'])
                    acc[(name, gn, 'over')].append(r['gt_overshoot_levels'])
            if i % 50 == 49:
                status(a.status, f'gt {i + 1}/{len(files)}')

        # ---- 3. real MAG160 frames vs unguarded v5 of the size ------------------------------
        keep = {}
        for fname, t in (read_fields(pathlib.Path(a.real)) if a.real else ()):
            lo, hi = np.percentile(t, [1, 99])
            x = np.clip((t - lo) / max(hi - lo, 1e-6), 0, 1).astype(np.float32)
            cur = torch.from_numpy(x)[None, None].to(dev)
            outs = {}
            for name, (net, arch, in_ch) in nets.items():
                y0 = net(cur.repeat(1, in_ch, 1, 1))
                for gn, gv in GUARDS.items():
                    outs[(name, gn)] = guard(y0, cur, gv)[0].mean(0).clamp(0, 1).cpu().numpy()
            for size in set(size_of.values()):
                ref = outs[(f'v5_{size}', 'none')]
                gr = grad(ref)
                edge = gr >= np.percentile(gr, 95)
                hf_ref = (ref - cv2.GaussianBlur(ref, (0, 0), 1.5)).std()
                for (name, gn), y in outs.items():
                    if size_of[name] != size:
                        continue
                    gy = grad(y)
                    acc[(name, gn, 'edge')].append(gy[edge].mean() / gr[edge].mean())
                    acc[(name, gn, 'hf')].append((y - cv2.GaussianBlur(y, (0, 0), 1.5)).std() / hf_ref)
            if a.save_real:
                keep[fname] = {'x': x, **{f'{n}|{gn}': y.astype(np.float16) for (n, gn), y in outs.items()
                                          if size_of[n] == 'full'}}
        if keep:
            np.savez_compressed(out / 'real_full.npz', **{f'{f}||{k}': v for f, d in keep.items()
                                                       for k, v in d.items()})
    status(a.status, 'real done')

    # ---- table ----------------------------------------------------------------------------
    cols = ['plain_still', 'plain_handheld', 'second_order_still', 'second_order_handheld',
            'B6', 'B10', 'over', 'edge', 'hf']
    rows = []
    for name in nets:
        for gn in GUARDS:
            rows.append({'size': size_of[name], 'model': name, 'guard': gn,
                         **{c: float(np.mean(acc[(name, gn, c)])) if acc[(name, gn, c)] else float('nan')
                            for c in cols}})
    with open(out / 'guard.csv', 'w', newline='') as fh:
        wr = csv.DictWriter(fh, fieldnames=list(rows[0]))
        wr.writeheader()
        wr.writerows(rows)
    lines = []
    for size in dict.fromkeys(size_of.values()):
        v5 = next(r for r in rows if r['model'] == f'v5_{size}' and r['guard'] == 'none')
        lines.append(f"== {size}: v5 plain {v5['plain_still']:.2f}/{v5['plain_handheld']:.2f} "
                     f"so {v5['second_order_still']:.2f}/{v5['second_order_handheld']:.2f} "
                     f"B6 {v5['B6']:.2f} B10 {v5['B10']:.2f}")
        for r in rows:
            if r['size'] != size:
                continue
            ok = (r['plain_still'] > v5['plain_still'] and r['plain_handheld'] > v5['plain_handheld']
                  and r['B6'] <= v5['B6'] and r['B10'] <= v5['B10'])
            lines.append(f"  {r['model']:18s} {r['guard']:4s} plain {r['plain_still']:.2f}/{r['plain_handheld']:.2f} "
                         f"so {r['second_order_still']:.2f}/{r['second_order_handheld']:.2f} | "
                         f"B6 {r['B6']:5.2f} B10 {r['B10']:4.2f} over {r['over']:.3f} | "
                         f"edge {r['edge']:.3f} hf {r['hf']:.3f} "
                         f"{'P' if ok else '-'}{'E' if r['edge'] >= 1.0 else ('e' if r['edge'] >= 0.99 else '-')}")
    (out / 'summary.txt').write_text('\n'.join(lines) + '\n')
    print('\n'.join(lines))
    status(a.status, 'ALLDONE')
    return 0


if __name__ == '__main__':
    sys.exit(main())
