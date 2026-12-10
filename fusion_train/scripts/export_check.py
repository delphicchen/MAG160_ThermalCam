"""C0 step 2: can the planned guided-SR shape go through pnnx → ncnn, and what does it cost?

A demo network with the planned parts (visible encoder, flow regression at LR/2 and LR,
GridSample warp at the 160×120 grid only, SRVGG-style body, visible features injected at 2×,
pixelshuffle to 640×480, two output channels: thermal field + coverage alpha) is traced,
exported with pnnx, run with ncnn on this machine's CPU, and compared with PyTorch.
Random weights: this checks operators and shapes, not quality. Also prints MACs per part and
the phone estimate (SR full 7.3 GMAC = 47 ms on the user's phone → ~6.4 ms/GMAC).

usage: python export_check.py [--out DIR]
"""
import argparse, os, sys
import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

LR_H, LR_W = 120, 160          # thermal grid (the app feeds the oriented field; 160×120 shown)
MS_PER_GMAC = 47 / 7.3


def conv(cin, cout, s=1):
    return nn.Conv2d(cin, cout, 3, s, 1)


class GuidedSRDemo(nn.Module):
    def __init__(s, vf=32, bf=48, nb=8):
        super().__init__()
        act = lambda c: nn.PReLU(c)
        # visible encoder: HR → 1/2 → 1/4 (= LR grid) → 1/8 (= LR/2)
        s.v2 = nn.Sequential(conv(1, 16, 2), act(16))
        s.v4 = nn.Sequential(conv(16, vf, 2), act(vf))
        s.v8 = nn.Sequential(conv(vf, vf, 2), act(vf))
        # thermal encoder at LR, and its LR/2 copy for the coarse flow
        s.t1 = nn.Sequential(conv(1, vf), act(vf))
        s.t2 = nn.Sequential(conv(vf, vf, 2), act(vf))
        # flow: coarse at LR/2, refined at LR (in LR pixels)
        s.fc = nn.Sequential(conv(2 * vf, 48), act(48), conv(48, 48), act(48), conv(48, 32), act(32), conv(32, 2))
        s.fr = nn.Sequential(conv(2 * vf + 2, 32), act(32), conv(32, 32), act(32), conv(32, 2))
        # SRVGG-style body at LR on [warped thermal features, visible 1/4 features]
        body = [conv(2 * vf, bf), act(bf)]
        for _ in range(nb):
            body += [conv(bf, bf), act(bf)]
        body += [conv(bf, 4 * 12)]
        s.body = nn.Sequential(*body)
        s.up2 = nn.Sequential(conv(12 + 16, 16), act(16), conv(16, 4 * 2))
        ys, xs = torch.meshgrid(torch.linspace(-1, 1, LR_H), torch.linspace(-1, 1, LR_W), indexing='ij')
        s.register_buffer('base', torch.stack([xs, ys], -1)[None])          # 1×H×W×2
        s.register_buffer('px2n', torch.tensor([2.0 / (LR_W - 1), 2.0 / (LR_H - 1)]).view(1, 2, 1, 1))

    def forward(s, t, v):
        v2 = s.v2(v)
        v4 = s.v4(v2)
        v8 = s.v8(v4)
        t1 = s.t1(t)
        t2 = s.t2(t1)
        f = s.fc(torch.cat([t2, v8], 1))
        f = F.interpolate(f, scale_factor=2.0, mode='bilinear', align_corners=False) * 2.0
        f = f + s.fr(torch.cat([t1, v4, f], 1))
        grid = s.base + (f * s.px2n).permute(0, 2, 3, 1)
        tw = F.grid_sample(torch.cat([t, t1], 1), grid, mode='bilinear', padding_mode='zeros',
                           align_corners=True)                               # LR only
        x = F.pixel_shuffle(s.body(torch.cat([tw[:, 1:], v4], 1)), 2)
        x = F.pixel_shuffle(s.up2(torch.cat([x, v2], 1)), 2)
        base = F.interpolate(tw[:, :1], scale_factor=4.0, mode='bilinear', align_corners=False)
        field = x[:, :1] + base
        alpha = torch.sigmoid(x[:, 1:2])
        return torch.cat([field, alpha], 1)


def macs(model, t, v):
    """Conv MACs per top-level part (convs dominate; GridSample / Interp / PReLU are small)."""
    tot = {}

    def hook(name):
        def h(m, i, o):
            k = m.kernel_size[0] * m.kernel_size[1] * m.in_channels // m.groups
            tot[name] = tot.get(name, 0) + o.numel() * k
        return h
    hs = [m.register_forward_hook(hook(n.split('.')[0])) for n, m in model.named_modules()
          if isinstance(m, nn.Conv2d)]
    with torch.no_grad():
        model(t, v)
    for h in hs:
        h.remove()
    return tot


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', default='export_check_out')
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    torch.manual_seed(0)
    m = GuidedSRDemo().eval()
    t = torch.rand(1, 1, LR_H, LR_W)
    v = torch.rand(1, 1, LR_H * 4, LR_W * 4)

    parts = macs(m, t, v)
    g = sum(parts.values()) / 1e9
    print('params %.0f k' % (sum(p.numel() for p in m.parameters()) / 1e3))
    for k, val in parts.items():
        print(f'  {k:5s} {val / 1e9:6.2f} GMAC')
    print(f'total {g:.2f} GMAC → phone ≈ {g * MS_PER_GMAC:.0f} ms (budget 7.3 GMAC ≈ 47 ms)')

    with torch.no_grad():
        ref = m(t, v).numpy()
    import pnnx
    pt = os.path.join(a.out, 'guided_demo.pt')
    pnnx.export(m, pt, (t, v))
    param = pt.replace('.pt', '.ncnn.param')
    layers = [ln.split()[0] for ln in open(param).read().splitlines()[2:] if ln.strip()]
    print('ncnn layers:', {k: layers.count(k) for k in sorted(set(layers))})

    import ncnn
    net = ncnn.Net()
    net.opt.use_fp16_packed = net.opt.use_fp16_storage = net.opt.use_fp16_arithmetic = False
    net.load_param(param)
    net.load_model(pt.replace('.pt', '.ncnn.bin'))
    # ncnn.Mat wraps the numpy buffer without copying: keep the arrays alive while it runs
    tn, vn = t[0].numpy().copy(), v[0].numpy().copy()
    ex = net.create_extractor()
    ex.input('in0', ncnn.Mat(tn))
    ex.input('in1', ncnn.Mat(vn))
    ret, out = ex.extract('out0')
    got = np.array(out)[None]
    print('ncnn out', got.shape, 'torch out', ref.shape)
    d = np.abs(got - ref)
    print(f'max |ncnn − torch| field {d[:, 0].max():.2e}  alpha {d[:, 1].max():.2e}')
    ok = ret == 0 and got.shape == ref.shape and d.max() < 1e-3
    print('EXPORT CHECK', 'OK' if ok else 'FAILED')
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()
