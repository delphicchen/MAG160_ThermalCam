"""Global alignment residual nets for approach A: predict (ddx, ddy) on top of the
FusionCalibration so the existing render() + Thermal SR pipeline runs unchanged.

Inputs (any range; each is standardised per sample inside the net):
  t  (B, 1, 30, 40)  thermal under the calibrated footprint, landscape
  v  (B, 1, 60, 80)  visible crop of that footprint, same orientation
                     (SearchAlignNet: a larger window around it, see margins())
Output (B, 3): [ddx, ddy, c] — where thermal content shows up in the footprint,
  as a fraction of its width / height: content at thermal x sits at visible
  x + ddx·W. The app adds ddx / zoom to the registration's dx (dy likewise).
  c: SearchAlignNet's softmax peak (match confidence); 0 for the older nets.
  ScaleSearchAlignNet adds a fourth, ds = ln(footprint / thermal content): the app's
  zoom × e^ds fits.
"""
import math

import torch
import torch.nn as nn
import torch.nn.functional as F


def _act(c, act):
    return nn.PReLU(c) if act == 'prelu' else nn.ReLU(inplace=True)


def _cv(cin, cout, s=1, act='prelu'):
    return nn.Sequential(nn.Conv2d(cin, cout, 3, s, 1, bias=False), nn.BatchNorm2d(cout), _act(cout, act))


class _Res(nn.Module):
    """Two 3×3 convs with a skip: more context at the feature grid (plain ops for an NPU)."""

    def __init__(self, c, act):
        super().__init__()
        self.body = nn.Sequential(_cv(c, c, 1, act), nn.Conv2d(c, c, 3, 1, 1, bias=False), nn.BatchNorm2d(c))
        self.act = _act(c, act)

    def forward(self, x):
        return self.act(x + self.body(x))


def _std(x):
    m = x.mean((2, 3), keepdim=True)
    d = x - m
    return d / torch.sqrt((d * d).mean((2, 3), keepdim=True) + 1e-4)


class TinyAlignNet(nn.Module):
    """Concat both encodings, convolve, global pool, linear head."""

    def __init__(self, base=16):
        super().__init__()
        self.enc_t = nn.Sequential(_cv(1, base, 1), _cv(base, base * 2, 2), _cv(base * 2, base * 2, 2))
        self.enc_v = nn.Sequential(_cv(1, base, 2), _cv(base, base * 2, 2), _cv(base * 2, base * 2, 2))
        self.fuse = nn.Sequential(_cv(base * 4, base * 2, 1), _cv(base * 2, base, 1))
        self.head = nn.Linear(base, 3)
        nn.init.zeros_(self.head.weight)
        nn.init.zeros_(self.head.bias)

    def forward(self, t, v):
        f = self.fuse(torch.cat([self.enc_t(_std(t)), self.enc_v(_std(v))], 1))
        return self.head(f.mean((-2, -1)))


class CorrAlignNet(nn.Module):
    """Explicit global correlation: cosine similarity of the two 15×20 feature maps at
    every displacement within ±R cells, averaged over the overlap, soft-argmax."""

    def __init__(self, base=16, R=4, fh=15, fw=20):
        super().__init__()
        self.R = R
        self.enc_t = nn.Sequential(_cv(1, base, 1), _cv(base, base * 2, 2), _cv(base * 2, base * 2, 1),
                                   nn.Conv2d(base * 2, base * 2, 3, 1, 1))
        self.enc_v = nn.Sequential(_cv(1, base, 2), _cv(base, base * 2, 2), _cv(base * 2, base * 2, 1),
                                   nn.Conv2d(base * 2, base * 2, 3, 1, 1))
        self.temp = nn.Parameter(torch.tensor(20.0))
        d = torch.arange(-R, R + 1, dtype=torch.float32)
        dy, dx = torch.meshgrid(d, d, indexing='ij')
        self.register_buffer('gx', (dx.reshape(1, -1) / fw))
        self.register_buffer('gy', (dy.reshape(1, -1) / fh))
        # the zero padding leaves (fh-|dy|)(fw-|dx|) overlapping cells per displacement
        self.register_buffer('inv_n', 1.0 / ((fh - dy.abs()) * (fw - dx.abs())).reshape(1, -1))

    def forward(self, t, v):
        ft = F.normalize(self.enc_t(_std(t)), dim=1)
        fv = F.normalize(self.enc_v(_std(v)), dim=1)
        H, W = ft.shape[-2:]
        R = self.R
        fvp = F.pad(fv, (R, R, R, R))
        cs = [(ft * fvp[:, :, i:i + H, j:j + W]).sum(1, keepdim=True)
              for i in range(2 * R + 1) for j in range(2 * R + 1)]
        s = torch.cat(cs, 1).sum((2, 3)) * self.inv_n * self.temp
        p = F.softmax(s, 1)
        dx = (p * self.gx).sum(1, keepdim=True)
        dy = (p * self.gy).sum(1, keepdim=True)
        return torch.cat([dx, dy, dx * 0], 1)


class SearchAlignNet(nn.Module):
    """Template match: the visible input is a search window, the footprint grown by
    rx/fw of its width and ry/fh of its height on every side (same pixel density, 80×60
    per footprint), so every displacement within ±rx, ±ry cells compares the whole
    thermal map with real visible content — nothing is padded, the overlap never shrinks.
    Output and label are as CorrAlignNet's: fractions of the footprint, not of the window.

      t (B, 1, 30, 40)   v (B, 1, 60 + 8·ry, 80 + 8·rx)
    """

    def __init__(self, base=16, rx=7, ry=5, fh=15, fw=20, extra=0, act='prelu'):
        super().__init__()
        self.rx, self.ry, self.fh, self.fw = rx, ry, fh, fw
        self.v_size = (4 * (fh + 2 * ry), 4 * (fw + 2 * rx))      # (h, w)
        c = base * 2

        def enc(s0):        # extra: residual blocks at the feature grid (wider context)
            return nn.Sequential(_cv(1, base, s0, act), _cv(base, c, 2, act), _cv(c, c, 1, act),
                                 *[_Res(c, act) for _ in range(extra)], nn.Conv2d(c, c, 3, 1, 1))
        self.enc_t = enc(1)
        self.enc_v = enc(2)
        self.temp = nn.Parameter(torch.tensor(20.0))
        dy, dx = torch.meshgrid(torch.arange(-ry, ry + 1, dtype=torch.float32),
                                torch.arange(-rx, rx + 1, dtype=torch.float32), indexing='ij')
        self.register_buffer('gx', dx.reshape(1, -1) / fw)
        self.register_buffer('gy', dy.reshape(1, -1) / fh)

    def forward(self, t, v):
        ft = F.normalize(self.enc_t(_std(t)), dim=1)
        fv = F.normalize(self.enc_v(_std(v)), dim=1)
        H, W = self.fh, self.fw
        cs = [(ft * fv[:, :, i:i + H, j:j + W]).sum(1, keepdim=True)
              for i in range(2 * self.ry + 1) for j in range(2 * self.rx + 1)]
        s = torch.cat(cs, 1).mean((2, 3)) * self.temp
        p = F.softmax(s, 1)
        dx = (p * self.gx).sum(1, keepdim=True)
        dy = (p * self.gy).sum(1, keepdim=True)
        # third output: the softmax peak — how sure the match is (the app gates on it)
        return torch.cat([dx, dy, p.amax(1, keepdim=True)], 1)


def _resample(n, sigma):
    """(n, n) linear resampling of n cells about their centre: out[i] reads the input at
    (i + ½ − n/2)·sigma + n/2 − ½, bilinear; nothing past the edge (sigma > 1 shrinks the
    content, the rim reads zero)."""
    r = torch.zeros(n, n)
    for i in range(n):
        x = (i + 0.5 - n / 2) * sigma + n / 2 - 0.5
        j0 = math.floor(x)
        for j, w in ((j0, 1 - (x - j0)), (j0 + 1, x - j0)):
            if 0 <= j < n:
                r[i, j] += w
    return r


class ScaleSearchAlignNet(SearchAlignNet):
    """SearchAlignNet that also measures scale (v5): the thermal feature map is resampled
    at K zooms e^gs (fixed matrices: two MatMuls each) and every one is matched against the
    search window — one dynamic-weight convolution. The shift: one softmax over (zoom, dy, dx)
    as before. The zoom has its own: each zoom's score where the shift matched, sharpened by
    its own temperature — 4 % of zoom moves the map's edge by under a cell and its centre not
    at all, so under the shift's temperature every zoom looked alike (v5a learnt ~nothing).
    Outputs [ddx, ddy, c, ds]: ds = E[gs], ln of how much bigger the footprint is than the
    thermal content; c = the peak over displacements of the zoom-summed softmax (comparable
    to SearchAlignNet's).

    srange: the largest zoom hypothesis, |ln|; labels stay a little inside it."""

    def __init__(self, scales=5, srange=0.08, **kw):
        super().__init__(**kw)
        self.K, self.srange = scales, srange
        ls = torch.linspace(-srange, srange, scales)
        ry = torch.stack([_resample(self.fh, math.exp(l)) for l in ls.tolist()])
        rx = torch.stack([_resample(self.fw, math.exp(l)).t() for l in ls.tolist()])
        self.register_buffer('ry_m', ry)                       # (K, fh, fh)
        self.register_buffer('rx_m', rx)                       # (K, fw, fw), transposed
        nd = (2 * self.ry + 1) * (2 * self.rx + 1)
        # shrunk hypotheses leave a zero rim: score per cell actually covered
        cov = torch.stack([ry[k].sum(1)[:, None] * rx[k].sum(0)[None, :] for k in range(scales)]).mean((1, 2))
        self.register_buffer('inv_cov', (1 / cov).repeat_interleave(nd).reshape(1, -1) / (self.fh * self.fw))
        self.register_buffer('gs', ls.repeat_interleave(nd).reshape(1, -1))
        self.register_buffer('gxs', self.gx.repeat(1, scales))
        self.register_buffer('gys', self.gy.repeat(1, scales))
        self.register_buffer('gsk', ls.reshape(1, -1))
        self.log_ts = nn.Parameter(torch.tensor(math.log(100.0)))   # zoom temperature, e^

    def forward(self, t, v):
        ft = F.normalize(self.enc_t(_std(t)), dim=1)
        fv = F.normalize(self.enc_v(_std(v)), dim=1)
        B, C = ft.shape[:2]
        fk = torch.stack([torch.matmul(torch.matmul(self.ry_m[k], ft), self.rx_m[k]) for k in range(self.K)], 1)
        # every template against the window: a correlation is a convolution with it
        s = F.conv2d(fv.reshape(1, B * C, fv.shape[2], fv.shape[3]),
                     fk.reshape(B * self.K, C, self.fh, self.fw), groups=B)
        s = s.reshape(B, -1) * self.inv_cov                      # cosine per cell
        p = F.softmax(s * self.temp, 1)
        dx = (p * self.gxs).sum(1, keepdim=True)
        dy = (p * self.gys).sum(1, keepdim=True)
        pm = p.reshape(B, self.K, -1).sum(1, keepdim=True)        # where it matched, any zoom
        sk = (s.reshape(B, self.K, -1) * pm).sum(2)               # each zoom's score there
        q = F.softmax(sk * torch.exp(self.log_ts), 1)
        ds = (q * self.gsk).sum(1, keepdim=True)
        c = pm.amax(2)
        return torch.cat([dx, dy, c, ds], 1)


ARCHS = {'tiny': TinyAlignNet, 'corr': CorrAlignNet, 'search': SearchAlignNet,
         'search24': lambda: SearchAlignNet(base=24),
         # bigger, NPU-friendly encoders (ReLU, residual context) — PLAN_NPU_ALIGN.md stage 1
         'search32': lambda: SearchAlignNet(base=32, act='relu'),
         'search32d': lambda: SearchAlignNet(base=32, extra=2, act='relu'),
         'search48d': lambda: SearchAlignNet(base=48, extra=3, act='relu'),
         # v5: shift + scale
         'scale24': lambda: ScaleSearchAlignNet(base=24),
         'scale32d': lambda: ScaleSearchAlignNet(base=32, extra=2, act='relu'),
         'scale32d7': lambda: ScaleSearchAlignNet(scales=7, srange=0.09, base=32, extra=2, act='relu')}


def make(arch):
    return ARCHS[arch]()


def margins(m):
    """(mx, my): how far the visible input reaches past the footprint on each side, as
    fractions of the footprint; 0 for nets fed the footprint itself."""
    return (m.rx / m.fw, m.ry / m.fh) if isinstance(m, SearchAlignNet) else (0.0, 0.0)


def v_size(m):
    """The visible input's (h, w)."""
    return m.v_size if isinstance(m, SearchAlignNet) else (60, 80)
