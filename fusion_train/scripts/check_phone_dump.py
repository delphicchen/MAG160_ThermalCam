"""Check the app's AI colouring against PyTorch on exactly what the phone ran (C3).

The app's fusion dump (drawer → Fusion → save burst, with Wide + AI colouring on; then
"Share dumps") writes per frame `fd_<stamp>.json` plus, with AI colouring, the network's own
inputs and outputs in its geometry: `.ai_t.f32` (thermal, 0..1), `.ai_v.u8` (visible crop),
`.ai_out.u8` (field), `.ai_cov.u8` (coverage); and `.png`, the frame as shown.

For each such frame this reruns the model on the same inputs and reports
  - phone vs PyTorch field difference in 8-bit steps (fp16 / Vulkan error),
  - the flow the network applied (median / p95 |f1| in field px; how far it moved things),
and writes a panel: visible crop | phone output | PyTorch output | |diff|×8 | flow magnitude.

    python fusion_train/scripts/check_phone_dump.py --dump <unzipped fusion_dump dir> \\
        --ckpt fusion_train/runs/v4b_ft/ema_0020000.pth --out <dir>
"""
import argparse
import glob
import json
import os
import sys

import cv2
import numpy as np
import torch

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
from guided.model import ARCHS, make_net  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--dump', required=True)
    ap.add_argument('--ckpt', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--sarg', default='neutral')
    ap.add_argument('--arch', default='full', choices=list(ARCHS))
    ap.add_argument('--bf', type=int)
    ap.add_argument('--nb', type=int)
    ap.add_argument('--corr-ry', type=int, default=15)
    ap.add_argument('--corr-rx', type=int)
    ap.add_argument('--beta0', type=float, default=10.0)
    ap.add_argument('--match-edges', type=int, default=1)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)

    net = make_net(a).eval()
    st = torch.load(a.ckpt, map_location='cpu')
    net.load_state_dict(st.get('ema', st) if isinstance(st, dict) and 'ema' in st else st)

    for js in sorted(glob.glob(os.path.join(a.dump, 'fd_*.json'))):
        meta = json.load(open(js))
        ai = meta.get('ai')
        stem = js[:-len('.json')]
        if not ai or not ai.get('kept') or not os.path.exists(stem + '.ai_t.f32'):
            continue
        w, h = ai['net_w'], ai['net_h']
        t = np.fromfile(stem + '.ai_t.f32', '<f4').reshape(h, w)
        v = np.fromfile(stem + '.ai_v.u8', np.uint8).reshape(4 * h, 4 * w)
        phone = np.fromfile(stem + '.ai_out.u8', np.uint8).reshape(4 * h, 4 * w)
        pcov = np.fromfile(stem + '.ai_cov.u8', np.uint8).reshape(4 * h, 4 * w)
        with torch.no_grad():
            field, cover, flows = net(torch.from_numpy(t)[None, None],
                                             torch.from_numpy(v.astype(np.float32) / 255)[None, None],
                                             with_flows=True)
        ref = (field[0, 0].clamp(0, 1).numpy() * 255 + 0.5).astype(np.uint8)
        d = np.abs(ref.astype(int) - phone.astype(int))
        cd = np.abs((cover[0, 0].clamp(0, 1).numpy() * 255 + 0.5).astype(int) - pcov.astype(int))
        mag = flows[-1][0].norm(dim=0).numpy()             # the finest flow, field px
        print(f'{os.path.basename(stem)}: {w}x{h} transpose={ai["transpose"]} '
              f'vulkan={ai.get("vulkan")} ms={ai.get("ms")} | field diff mean {d.mean():.2f} '
              f'p99 {np.percentile(d, 99):.0f} max {d.max()} (8-bit) · cover diff max {cd.max()} | '
              f'flow median {np.median(mag):.1f} p95 {np.percentile(mag, 95):.1f} px')
        flow = cv2.resize(np.clip(mag / 20.0 * 255, 0, 255).astype(np.uint8), (4 * w, 4 * h),
                          interpolation=cv2.INTER_NEAREST)
        diff = np.clip(d * 8, 0, 255).astype(np.uint8)
        panel = np.concatenate([v, phone, ref, diff, flow], 1)
        cv2.imwrite(os.path.join(a.out, os.path.basename(stem) + '_check.png'), panel)


if __name__ == '__main__':
    main()
