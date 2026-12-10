"""Export GuidedSR through pnnx to ncnn at a fixed field size and check ncnn against PyTorch.

Inputs in0 = thermal field (1, 1, h, w), in1 = visible crop (1, 1, 4h, 4w); outputs out0 = field,
out1 = coverage, both (1, 1, 4h, 4w). The flow grids become constants, so one export serves one
field size (the app: 160×120, or 120×160 when the frame is rotated).

usage: export_guided.py [--ckpt ema_NNN.pth] [--h 120] [--w 160] [--out DIR]
"""
import argparse, os, sys

import numpy as np
import torch

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
from guided.model import ARCHS, count_macs, make_net  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--ckpt')
    ap.add_argument('--h', type=int, default=120)
    ap.add_argument('--w', type=int, default=160)
    ap.add_argument('--arch', default='full', choices=list(ARCHS))
    ap.add_argument('--bf', type=int, help='body width (default: full 48, lite 32)')
    ap.add_argument('--nb', type=int, help='body depth (default: full 8, lite 3)')
    ap.add_argument('--corr-ry', type=int, default=15, help='cost-volume reach along y at /4 (0 = none)')
    ap.add_argument('--corr-rx', type=int, help='cost-volume reach along x at /4 (default: full 5, lite 3)')
    ap.add_argument('--match-edges', type=int, default=1, help='match on normalised gradient magnitude (1) or the images (0)')
    ap.add_argument('--sarg', default='raw', choices=['raw', 'neutral'])
    ap.add_argument('--beta0', type=float, default=10.0)
    ap.add_argument('--out', default='export_guided_out')
    ap.add_argument('--no-perturb', action='store_true', help='keep the zero-initialised flow heads')
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    torch.manual_seed(0)
    m = make_net(a).eval()
    if a.ckpt:
        st = torch.load(a.ckpt, map_location='cpu')
        m.load_state_dict(st.get('ema', st) if isinstance(st, dict) and 'ema' in st else st)
    elif not a.no_perturb:        # random flow heads too, so the warps are exercised
        for f in [getattr(m, k)[-1] for k in ('f4', 'f2', 'f1') if hasattr(m, k)]:
            torch.nn.init.normal_(f.weight, std=0.05)
    t = torch.rand(1, 1, a.h, a.w)
    v = torch.rand(1, 1, 4 * a.h, 4 * a.w)
    g = count_macs(m, a.h, a.w) / 1e9
    print(f'params {sum(p.numel() for p in m.parameters()) / 1e3:.0f} k, {g:.2f} GMAC at {a.w}x{a.h} '
          f'→ phone ≈ {g * 47 / 7.3:.0f} ms')
    with torch.no_grad():
        ref = [x.numpy() for x in m(t, v)]

    import pnnx
    pt = os.path.join(a.out, f'guided_{a.w}x{a.h}.pt')
    pnnx.export(m, pt, (t, v))
    param = pt.replace('.pt', '.ncnn.param')
    layers = [ln.split()[0] for ln in open(param).read().splitlines()[2:] if ln.strip()]
    print('ncnn layers:', {k: layers.count(k) for k in sorted(set(layers))})

    import ncnn
    net = ncnn.Net()
    net.opt.use_fp16_packed = net.opt.use_fp16_storage = net.opt.use_fp16_arithmetic = False
    net.load_param(param)
    net.load_model(pt.replace('.pt', '.ncnn.bin'))
    tn, vn = t[0].numpy().copy(), v[0].numpy().copy()      # ncnn.Mat does not copy: keep alive
    ex = net.create_extractor()
    ex.input('in0', ncnn.Mat(tn))
    ex.input('in1', ncnn.Mat(vn))
    ok = True
    for i, r in enumerate(ref):
        ret, o = ex.extract(f'out{i}')
        o = np.array(o)[None]
        d = float(np.abs(o - r).max()) if o.shape == r.shape else float('inf')
        md = float(np.abs(o - r).mean()) if o.shape == r.shape else float('inf')
        print(f'out{i} ncnn {o.shape} torch {r.shape} max |diff| {d:.2e} mean {md:.1e}')
        # under one 8-bit display step: on random-noise input a 0.002 px flow difference (float
        # rounding through the soft-argmax and warps) already moves the field by ~1.5e-3 and
        # the trained v4b_ft's mean by 6e-4; on real frames it is 1.6e-3 max, 7e-5 mean
        ok &= ret == 0 and d < 1 / 255 and md < 1e-3
    print('EXPORT', 'OK' if ok else 'FAILED')
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()
