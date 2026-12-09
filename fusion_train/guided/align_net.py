"""Global alignment residual nets for approach A: predict (ddx, ddy) on top of the
FusionCalibration so the existing render() + Thermal SR pipeline runs unchanged.

Inputs (any range; each is standardised per sample inside the net):
  t  (B, 1, 30, 40)  thermal under the calibrated footprint, landscape
  v  (B, 1, 60, 80)  visible crop of that footprint, same orientation
                     (SearchAlignNet: a larger window around it, see margins())
Output (B, 3): [ddx, ddy, 0] — where thermal content shows up in the footprint,
  as a fraction of its width / height: content at thermal x sits at visible
  x + ddx·W. The app adds ddx / zoom to the registration's dx (dy likewise).
"""
import torch
import torch.nn as nn
import torch.nn.functional as F


def _cv(cin, cout, s=1):
    return nn.Sequential(nn.Conv2d(cin, cout, 3, s, 1, bias=False), nn.BatchNorm2d(cout), nn.PReLU(cout))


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

    def __init__(self, base=16, rx=7, ry=5, fh=15, fw=20):
        super().__init__()
        self.rx, self.ry, self.fh, self.fw = rx, ry, fh, fw
        self.v_size = (4 * (fh + 2 * ry), 4 * (fw + 2 * rx))      # (h, w)
        self.enc_t = nn.Sequential(_cv(1, base, 1), _cv(base, base * 2, 2), _cv(base * 2, base * 2, 1),
                                   nn.Conv2d(base * 2, base * 2, 3, 1, 1))
        self.enc_v = nn.Sequential(_cv(1, base, 2), _cv(base, base * 2, 2), _cv(base * 2, base * 2, 1),
                                   nn.Conv2d(base * 2, base * 2, 3, 1, 1))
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
        return torch.cat([dx, dy, dx * 0], 1)


ARCHS = {'tiny': TinyAlignNet, 'corr': CorrAlignNet, 'search': SearchAlignNet,
         'search24': lambda: SearchAlignNet(base=24)}


def make(arch):
    return ARCHS[arch]()


def margins(m):
    """(mx, my): how far the visible input reaches past the footprint on each side, as
    fractions of the footprint; 0 for nets fed the footprint itself."""
    return (m.rx / m.fw, m.ry / m.fh) if isinstance(m, SearchAlignNet) else (0.0, 0.0)


def v_size(m):
    """The visible input's (h, w)."""
    return m.v_size if isinstance(m, SearchAlignNet) else (60, 80)
