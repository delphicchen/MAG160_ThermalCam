"""GuidedSR: visible-guided ×4 thermal SR that also undoes the sensor's misregistration
(PLAN_WIDE_COLORIZE.md, stage C).

Inputs: the thermal display field (b, 1, h, w), h and w multiples of 4, and the visible crop of the
calibrated footprint at 4× (b, 1, 4h, 4w). Output, on the visible grid: the thermal field (b, 1, 4h, 4w)
and its coverage (where the sensor frame holds the content; the app blends with it).

  visible encoder   HR → /2 (e2) → field grid (e4) → /2 (e8) → /4 (e16)
  thermal encoder   field grid (t1) → /2 (t2) → /4 (t4)
  cost volume       at /4: cosine of visible feature at p and thermal feature at p + d,
                    |dy| ≤ 15, |dx| ≤ 5 (±60 × ±20 field px) — finds the parallax of near and far
                    layers. Both from ONE encoder (the visible pooled to the field grid first)
  flow, coarse→fine at /4, /2 and the field grid: each level warps the thermal features by the
                    flow so far, reads them next to the visible features and adds a correction.
                    Flow is in pixels of its level; for output pixel p the sensor content is at
                    p + flow(p). Dilated convs at /4 reach well past ±20 field px.
  body              SRVGG-like at the field grid on [warped thermal features, visible features],
                    pixel-shuffled to /2, visible e2 joined, shuffled to HR, plus the warped
                    field upsampled bilinearly (the network learns a residual).

Every op exports through pnnx to ncnn (fusion_train/scripts/export_check.py): conv (dilated too),
PReLU, concat, bilinear interp, pixel shuffle, GridSample. ncnn has GridSample on the CPU only,
so warps happen on the small grids alone.
"""
import torch
import torch.nn as nn
import torch.nn.functional as F


def conv(cin, cout, s=1, d=1):
    return nn.Conv2d(cin, cout, 3, s, d, dilation=d)


def block(cin, cout, s=1, d=1):
    return nn.Sequential(conv(cin, cout, s, d), nn.PReLU(cout))


class Warp(nn.Module):
    """grid_sample by a flow in pixels (align_corners=True). Base grids are cached per size;
    `fixed_size` turns them into buffers for export."""

    def __init__(self):
        super().__init__()
        self._cache = {}

    def grid(self, h, w, dev, dtype):
        key = (h, w, dev, dtype)
        g = self._cache.get(key)
        if g is None:
            ys = torch.linspace(-1, 1, h, device=dev, dtype=dtype)
            xs = torch.linspace(-1, 1, w, device=dev, dtype=dtype)
            yy, xx = torch.meshgrid(ys, xs, indexing='ij')
            g = self._cache[key] = (torch.stack([xx, yy], -1)[None],
                                    torch.tensor([2.0 / max(w - 1, 1), 2.0 / max(h - 1, 1)],
                                                 device=dev, dtype=dtype).view(1, 2, 1, 1))
        return g

    def forward(self, x, flow, padding='border'):
        base, px2n = self.grid(flow.shape[2], flow.shape[3], flow.device, flow.dtype)
        g = base + (flow * px2n).permute(0, 2, 3, 1)
        return F.grid_sample(x, g, mode='bilinear', padding_mode=padding, align_corners=True)


class CSum(nn.Module):
    """Σ over the channels (keepdim) as a fixed 1×1 conv: ncnn's Convolution, which is fast on
    the phone's GPU and CPU, where its generic Reduction is not (C5, 2026-12-08). The weight is
    a non-persistent buffer, so checkpoints are unchanged."""

    def __init__(self, c):
        super().__init__()
        self.register_buffer('w', torch.ones(1, c, 1, 1), persistent=False)

    def forward(self, x):
        return F.conv2d(x, self.w)


class Edges(nn.Module):
    """Normalised gradient magnitude: |∇x| over its local mean. Thermal and visible share
    edges but not polarity or contrast; this keeps only where the edges are (MIND / NGF-like),
    so the matching encoder sees comparable images from the start. Fixed Sobel conv + pooling:
    exports as Convolution / UnaryOp / Pooling / BinaryOp."""

    def __init__(self, csum=False):
        super().__init__()
        self.sobel = nn.Conv2d(1, 2, 3, 1, 1, bias=False)
        k = torch.tensor([[-1.0, 0, 1], [-2, 0, 2], [-1, 0, 1]]) / 8
        self.sobel.weight.data.copy_(torch.stack([k, k.t()])[:, None])
        self.sobel.weight.requires_grad_(False)
        self.csum = CSum(2) if csum else None

    def forward(self, x):
        g = self.sobel(x)
        m = torch.sqrt((self.csum(g * g) if self.csum is not None else (g * g).sum(1, keepdim=True)) + 1e-6)
        return m / (F.avg_pool2d(m, 7, 1, 3, count_include_pad=False) + 0.01)


def _unit(x):
    """Unit length along channels (cosine similarity in the volume)."""
    return x / torch.sqrt((x * x).sum(1, keepdim=True) + 1e-6)


class Unit(nn.Module):
    """[_unit] with the channel sum as a [CSum]."""

    def __init__(self, c):
        super().__init__()
        self.csum = CSum(c)

    def forward(self, x):
        return x / torch.sqrt(self.csum(x * x) + 1e-6)


class Corr(nn.Module):
    """Cost volume: for each visible position p and offset d (|dy| ≤ ry, |dx| ≤ rx) the dot
    product of the visible feature at p with the thermal feature at p + d —
    (b, (2ry+1)(2rx+1), h, w). Long along y, where the parallax runs (the app turns the frames
    so). Built from unfold / reshape / multiply / sum: pnnx turns it into ncnn's Unfold,
    Reshape, BinaryOp and Reduction (checked against PyTorch to 1e-4). A view, not unsqueeze:
    ncnn's ExpandDims has no Vulkan path, so it cost a GPU → CPU → GPU round trip."""

    def __init__(self, ry, rx):
        super().__init__()
        self.ry, self.rx = ry, rx

    def forward(self, vis, th):
        b, c, h, w = vis.shape
        k = (2 * self.ry + 1) * (2 * self.rx + 1)
        u = F.unfold(th, (2 * self.ry + 1, 2 * self.rx + 1), padding=(self.ry, self.rx)).view(b, c, k, h, w)
        return (vis.view(b, c, 1, h, w) * u).sum(1)


class CorrShift(nn.Module):
    """[Corr] (same volume, same offset order) from ops ncnn runs fast on the phone's GPU and CPU:
    the c feature channels interleaved along x (Permute + Reshape: (1, h, w·c)), every offset
    a Crop of one zero-padded map (x offsets first: 2rx+1 crops, then 2ry+1 crops of those), the
    product with the visible map a channel-broadcast BinaryOp, and the sum over the c channels a
    1×c average pool × c. ncnn's Unfold, 4D multiply and Reduction cost 49 ms on the user's
    Mali-G720; grouped one-hot convs were slower still on the CPU (2026-12-08). Also the
    'neutral' mean over the offsets inside the frame. No weights: checkpoints are unchanged."""

    def __init__(self, ry, rx, c):
        super().__init__()
        self.ry, self.rx, self.c = ry, rx, c
        self.k = (2 * ry + 1) * (2 * rx + 1)
        self.pool = nn.AvgPool2d((1, c), (1, c))        # a fixed kernel: pnnx cannot take one from a shape
        self.csum_k = CSum(self.k)
        self._inside = {}

    def forward(self, vis, th):
        b, _, h, w = vis.shape
        c, ry, rx = self.c, self.ry, self.rx
        vi = vis.permute(0, 2, 3, 1).reshape(b, 1, h, w * c)
        tp = F.pad(th.permute(0, 2, 3, 1).reshape(b, 1, h, w * c), (rx * c, rx * c, ry, ry))
        sx = torch.cat([tp[:, :, :, j * c:j * c + w * c] for j in range(2 * rx + 1)], 1)
        s = torch.cat([sx[:, :, i:i + h] for i in range(2 * ry + 1)], 1)
        return self.pool(s * vi) * float(c)

    def inside(self, h, w, dev, dtype):
        """Which offsets land inside the frame (b=1, k, h, w) and 1 / their count: constants of
        the export."""
        key = (h, w, dev, dtype)
        if key not in self._inside:
            ins = F.unfold(torch.ones(1, 1, h, w, device=dev, dtype=dtype),
                           (2 * self.ry + 1, 2 * self.rx + 1), padding=(self.ry, self.rx)).view(1, self.k, h, w)
            self._inside[key] = (ins, 1.0 / ins.sum(1, keepdim=True))
        return self._inside[key]

    def neutral(self, cv):
        """The volume less its mean over the offsets inside the frame (zero outside)."""
        ins, inv_n = self.inside(cv.shape[2], cv.shape[3], cv.device, cv.dtype)
        mu = self.csum_k(cv * ins) * inv_n
        return (cv - mu) * ins


class GuidedSR(nn.Module):
    def __init__(self, vf=32, bf=48, nb=8, corr=(15, 5), cf=16, match_edges=True, sarg='raw', beta0=10.0):
        super().__init__()
        self.match_edges, self.sarg_mode = match_edges, sarg
        self.corr = Corr(*corr) if corr and corr[0] else None
        nc = (2 * corr[0] + 1) * (2 * corr[1] + 1) if self.corr is not None else 0
        if self.corr is not None:
            # one encoder for both images (the visible pooled to the field grid): at the start
            # their features already agree where the two images do, so the volume peaks at the
            # true offset and the network has something to learn from. Two separate random
            # encoders gave noise and the flow never moved (2026-12-07). 16 ch, unit length.
            self.edges = Edges() if match_edges else nn.Identity()
            self.menc = nn.Sequential(block(1, 16), block(16, 32, 2), block(32, 32), block(32, 32, 2),
                                      conv(32, cf))
            # soft-argmax: flow = Σ_d d · softmax(β · cos_d) — the volume's peak as a flow from the
            # first step, so the loss reaches the features directly; f4 learns a correction on top
            ry, rx = corr
            dy, dx = torch.meshgrid(torch.arange(-ry, ry + 1.0), torch.arange(-rx, rx + 1.0), indexing='ij')
            self.sarg = nn.Conv2d(nc, 2, 1, bias=False)
            self.sarg.weight.data.copy_(torch.stack([dx.flatten(), dy.flatten()])[:, :, None, None])
            self.sarg.weight.requires_grad_(False)
            self.beta = nn.Parameter(torch.tensor(float(beta0)))
        self.e2 = nn.Sequential(block(1, 16, 2), block(16, 16))
        self.e4 = nn.Sequential(block(16, vf, 2), block(vf, vf))
        self.e8 = block(vf, vf, 2)
        self.e16 = block(vf, vf, 2)
        self.t1 = nn.Sequential(block(1, vf), block(vf, vf))
        self.t2 = block(vf, vf, 2)
        self.t4 = block(vf, vf, 2)
        self.f4 = nn.Sequential(block(2 * vf + nc + (2 if nc else 0), 64), block(64, 64, d=2), block(64, 64, d=4),
                                block(64, 48, d=2), block(48, 32), conv(32, 2))
        self.f2 = nn.Sequential(block(2 * vf + 2, 48), block(48, 48, d=2), block(48, 32), conv(32, 2))
        self.f1 = nn.Sequential(block(2 * vf + 2, 32), block(32, 32), conv(32, 2))
        body = [block(2 * vf + 1, bf)] + [block(bf, bf) for _ in range(nb)] + [conv(bf, 4 * 12)]
        self.body = nn.Sequential(*body)
        self.up2 = nn.Sequential(block(12 + 16, 16), conv(16, 4))
        self.warp = Warp()
        for m in (self.f4[-1], self.f2[-1], self.f1[-1]):      # flows start at zero
            nn.init.zeros_(m.weight)
            nn.init.zeros_(m.bias)

    def forward(self, t, v, with_flows=False):
        e2 = self.e2(v)
        e4 = self.e4(e2)
        e8 = self.e8(e4)
        e16 = self.e16(e8)
        t1 = self.t1(t)
        t2 = self.t2(t1)
        t4 = self.t4(t2)
        x4 = [t4, e16]
        f0 = 0.0
        if self.corr is not None:
            mv = _unit(self.menc(self.edges(F.avg_pool2d(v, 4))))
            mt = _unit(self.menc(self.edges(t)))
            cv = self.corr(mv, mt)
            if self.sarg_mode == 'neutral':
                # the window (±15 cells) is taller than the frame, so many offsets land outside
                # it. 'neutral' counts them as average (similarity minus its in-frame mean, zero
                # outside): ~0 flow while features are poor. 'raw' leaves the zero padding, which
                # pulls the flow inward near the edges at first but passes a stronger signal.
                inside = self.corr(torch.ones_like(mv[:, :1]), torch.ones_like(mt[:, :1]))
                mu = (cv * inside).sum(1, keepdim=True) / inside.sum(1, keepdim=True)
                cv = (cv - mu) * inside
            f0 = self.sarg(torch.softmax(cv * self.beta, 1))
            x4 += [cv * 4.0, f0]
        f4 = f0 + self.f4(torch.cat(x4, 1))
        f = F.interpolate(f4, scale_factor=2.0, mode='bilinear', align_corners=False) * 2.0
        f2 = f + self.f2(torch.cat([self.warp(t2, f), e8, f], 1))
        f = F.interpolate(f2, scale_factor=2.0, mode='bilinear', align_corners=False) * 2.0
        f1 = f + self.f1(torch.cat([self.warp(t1, f), e4, f], 1))
        ones = torch.ones_like(t)
        tw = self.warp(torch.cat([t, t1, ones], 1), f1, padding='zeros')
        cov = tw[:, -1:]
        x = F.pixel_shuffle(self.body(torch.cat([tw[:, 1:-1], e4, cov], 1)), 2)
        x = F.pixel_shuffle(self.up2(torch.cat([x, e2], 1)), 2)
        base = self.warp(t, f1)                                  # border-padded, for the residual
        field = x + F.interpolate(base, scale_factor=4.0, mode='bilinear', align_corners=False)
        cover = F.interpolate(cov, scale_factor=4.0, mode='bilinear', align_corners=False)
        if with_flows:
            return field, cover, (f4, f2, f1)
        return field, cover


class GuidedLite(nn.Module):
    """GuidedSR cut for the phone's GPU (C5, 2026-12-08). On the user's phone the full net took
    150–190 ms on Vulkan where its MACs say ~43 ms: the cost volume's 4D multiply-add (6.5 M
    elements), conv inputs whose channel count is no multiple of 4 (ncnn's slow pack-1 path) and
    five GPU → CPU → GPU round trips (GridSample, ExpandDims) cost more than the convs.
    Same inputs, outputs and training as GuidedSR, but:
      - the cost volume of 8-channel features over (2ry+1)(2rx+1) offsets (a third of the
        elements), squeezed by a 1×1 conv before the f4 head
      - the flow refined once, on the field grid: 2 warps (the refinement's and the final one);
        the residual's base is the final warp's thermal channel over its coverage
      - every conv input of the big grids a multiple of 8 channels: t1 and e4 have vf − 1, so
        [t, t1, ones] + e4 and [warped t1, e4, flow] come to 2·vf
      - a lighter body (bf × nb at the field grid) and output stage
    test4 on the phone (Mali-G720): 104 ms on Vulkan, 49 of them up to the cost volume — ncnn's
    Unfold / 4D BinaryOp / Reduction are slow there. Since then the volume and every channel sum
    are crops, a broadcast multiply, pooling and 1×1 convs ([CorrShift], [CSum]): the same
    numbers, so the same checkpoints.
    """

    def __init__(self, vf=24, bf=32, nb=3, corr=(15, 3), cf=8, mf=24, cvc=30, c2=8, sarg='neutral',
                 beta0=10.0):
        super().__init__()
        assert (2 * vf) % 8 == 0 and (2 * vf + cvc + 2) % 8 == 0 and (c2 + 16) % 8 == 0
        self.sarg_mode = sarg
        ry, rx = corr
        self.corr = CorrShift(ry, rx, cf)
        nc = (2 * ry + 1) * (2 * rx + 1)
        self.edges = Edges(csum=True)
        self.unit = Unit(cf)
        self.menc = nn.Sequential(block(1, 16), block(16, mf, 2), block(mf, mf), block(mf, mf, 2), conv(mf, cf))
        dy, dx = torch.meshgrid(torch.arange(-ry, ry + 1.0), torch.arange(-rx, rx + 1.0), indexing='ij')
        self.sarg = nn.Conv2d(nc, 2, 1, bias=False)
        self.sarg.weight.data.copy_(torch.stack([dx.flatten(), dy.flatten()])[:, :, None, None])
        self.sarg.weight.requires_grad_(False)
        self.beta = nn.Parameter(torch.tensor(float(beta0)))
        self.cvc = nn.Sequential(nn.Conv2d(nc, cvc, 1), nn.PReLU(cvc))
        self.e2 = block(1, 16, 2)
        self.e4 = nn.Sequential(block(16, vf, 2), block(vf, vf - 1))
        self.e16 = nn.Sequential(block(vf - 1, vf, 2), block(vf, vf, 2))
        self.t1 = nn.Sequential(block(1, vf), block(vf, vf - 1))
        self.t4 = nn.Sequential(block(vf - 1, vf, 2), block(vf, vf, 2))
        self.f4 = nn.Sequential(block(2 * vf + cvc + 2, 48), block(48, 48, d=2), block(48, 48, d=4),
                                block(48, 32, d=2), conv(32, 2))
        self.f1 = nn.Sequential(block(2 * vf, 24), block(24, 24), conv(24, 2))
        self.body = nn.Sequential(block(2 * vf, bf), *[block(bf, bf) for _ in range(nb - 1)], conv(bf, 4 * c2))
        self.up2 = nn.Sequential(block(c2 + 16, 8), conv(8, 4))
        self.warp = Warp()
        for m in (self.f4[-1], self.f1[-1]):                  # flows start at zero
            nn.init.zeros_(m.weight)
            nn.init.zeros_(m.bias)

    def forward(self, t, v, with_flows=False):
        e2 = self.e2(v)
        e4 = self.e4(e2)
        e16 = self.e16(e4)
        t1 = self.t1(t)
        t4 = self.t4(t1)
        mv = self.unit(self.menc(self.edges(F.avg_pool2d(v, 4))))
        mt = self.unit(self.menc(self.edges(t)))
        cv = self.corr(mv, mt)
        if self.sarg_mode == 'neutral':                          # as GuidedSR
            cv = self.corr.neutral(cv)
        f0 = self.sarg(torch.softmax(cv * self.beta, 1))
        f4 = f0 + self.f4(torch.cat([t4, e16, self.cvc(cv * 4.0), f0], 1))
        f = F.interpolate(f4, scale_factor=4.0, mode='bilinear', align_corners=False) * 4.0
        f1 = f + self.f1(torch.cat([self.warp(t1, f), e4, f], 1))
        ones = torch.ones_like(t)
        tw = self.warp(torch.cat([t, t1, ones], 1), f1, padding='zeros')
        cov = tw[:, -1:]
        x = F.pixel_shuffle(self.body(torch.cat([tw, e4], 1)), 2)
        x = F.pixel_shuffle(self.up2(torch.cat([x, e2], 1)), 2)
        base = tw[:, :1] / cov.clamp(min=0.1)    # zero padding undone inside the frame (≤ 10× gain)
        field = x + F.interpolate(base, scale_factor=4.0, mode='bilinear', align_corners=False)
        cover = F.interpolate(cov, scale_factor=4.0, mode='bilinear', align_corners=False)
        if with_flows:
            return field, cover, (f4, f1)
        return field, cover


ARCHS = {'full': GuidedSR, 'lite': GuidedLite}


def make_net(a):
    """The network a train / export command line describes (--arch, --bf, --nb, --corr-ry,
    --corr-rx, --sarg, --beta0, --match-edges); unset sizes take the arch's defaults."""
    lite = a.arch == 'lite'
    kw = dict(bf=a.bf or (32 if lite else 48), nb=a.nb or (3 if lite else 8),
              corr=(a.corr_ry, a.corr_rx if a.corr_rx is not None else (3 if lite else 5)),
              sarg=a.sarg, beta0=a.beta0)
    if not lite:
        kw['match_edges'] = bool(a.match_edges)
    return ARCHS[a.arch](**kw)


def count_macs(model, h=120, w=160):
    """Conv MACs at a field size (the app: 160×120 or its rotation)."""
    tot = [0]

    def hook(m, i, o):
        tot[0] += o.numel() * m.kernel_size[0] * m.kernel_size[1] * m.in_channels // m.groups
    hs = [m.register_forward_hook(hook) for m in model.modules() if isinstance(m, nn.Conv2d)]
    with torch.no_grad():
        model(torch.zeros(1, 1, h, w), torch.zeros(1, 1, 4 * h, 4 * w))
    for x in hs:
        x.remove()
    return tot[0]
