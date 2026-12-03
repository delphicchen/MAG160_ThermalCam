#!/usr/bin/env python3
"""Edge sharpness on real frames, against a reference model (v5 of the same size).

Real captures have no ground truth, so this only compares models: at the reference
output's strongest edges (top 5 % gradient) how much contrast each model keeps, and how
much fine detail (output minus a σ 1.5 blur) it has. Ratios > 1 = sharper than the
reference. Added 2026-12-04: v6 trained on the first blur alone scored sharper than v5 on
CIDIS but was ~6 % softer at strong edges on real MAG160 frames (PLAN_V6.md).

Frames: the app's `.mgt` captures (each frame of each file) or `.npy` °C fields. Each is
stretched 1-99 % like the app's auto range; a multi-frame model gets the frame repeated
(a still scene).

    python scripts/real_sharpness.py --frames <dir> --ref v5 \\
        --model v5=srvgg:v5.pth --model v6=burst:v6_folded.pth [--csv out.csv]
"""
import argparse
import csv
import pathlib
import struct
import sys

import cv2
import numpy as np
import torch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from export_onnx import load_generator  # noqa: E402  (sibling script)


def read_fields(d: pathlib.Path):
    """(name, HxW °C) for every frame of every .mgt / .npy in d."""
    for p in sorted(d.iterdir()):
        if p.suffix == '.npy':
            yield p.stem, np.load(p).astype(np.float32)
        elif p.suffix == '.mgt':
            b = p.read_bytes()
            _, _, hs, w, h, _, _, _, _, n = struct.unpack('<4sHHHHHHqfI', b[:32])
            stride = 4 + w * h * 2
            for i in range(n or (len(b) - hs) // stride):
                yield f'{p.stem}#{i}', (np.frombuffer(b, '<i2', w * h, hs + i * stride + 4)
                                        .reshape(h, w).astype(np.float32) / 100.0)


def grad(x):
    gx = cv2.Sobel(x, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(x, cv2.CV_32F, 0, 1, ksize=3)
    return np.sqrt(gx * gx + gy * gy)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument('--frames', required=True, help='folder of .mgt / .npy captures')
    ap.add_argument('--model', action='append', required=True,
                    help='name=arch:path (arch srvgg | burst), repeatable')
    ap.add_argument('--ref', required=True, help='the name of the reference model')
    ap.add_argument('--key', default=None, help='state-dict key (default: params_ema, else params)')
    ap.add_argument('--csv', default=None)
    a = ap.parse_args()

    nets = {}
    for m in a.model:
        name, spec = m.split('=', 1)
        arch, path = spec.split(':', 1)
        key = a.key or ('params_ema' if 'params_ema' in torch.load(path, map_location='cpu') else 'params')
        nets[name] = load_generator(path, arch, key)
    if a.ref not in nets:
        print(f'--ref {a.ref} is not one of the models', file=sys.stderr)
        return 1

    acc = {k: [] for k in nets}
    n = 0
    for name, t in read_fields(pathlib.Path(a.frames)):
        lo, hi = np.percentile(t, [1, 99])
        x = np.clip((t - lo) / max(hi - lo, 1e-6), 0, 1).astype(np.float32)
        outs = {}
        with torch.no_grad():
            for k, (net, ch) in nets.items():
                inp = torch.from_numpy(np.stack([x] * ch)[None])
                outs[k] = net(inp)[0].mean(0).clamp(0, 1).numpy()
        ref = outs[a.ref]
        gr = grad(ref)
        edge = gr >= np.percentile(gr, 95)
        hf_ref = (ref - cv2.GaussianBlur(ref, (0, 0), 1.5)).std()
        for k, y in outs.items():
            g = grad(y)
            acc[k].append((g[edge].mean() / gr[edge].mean(),
                           (y - cv2.GaussianBlur(y, (0, 0), 1.5)).std() / hf_ref))
        n += 1
    if not n:
        print('no .mgt / .npy frames in', a.frames, file=sys.stderr)
        return 1
    rows = [{'model': k, 'edge_vs_ref': float(np.mean([r[0] for r in v])),
             'hf_vs_ref': float(np.mean([r[1] for r in v])), 'frames': n} for k, v in acc.items()]
    print(f'{n} real frames; reference {a.ref}')
    for r in rows:
        print(f"  {r['model']:28s} edge {r['edge_vs_ref']:.3f}  fine detail {r['hf_vs_ref']:.3f}")
    if a.csv:
        with open(a.csv, 'w', newline='') as fh:
            w = csv.DictWriter(fh, fieldnames=list(rows[0]))
            w.writeheader()
            w.writerows(rows)
    return 0


if __name__ == '__main__':
    sys.exit(main())
