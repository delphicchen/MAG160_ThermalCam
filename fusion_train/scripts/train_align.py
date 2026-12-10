"""Train an alignment residual net (guided/align_net.py) on aligned thermal+visible pairs.

Each sample cuts a thermal window and a visible window from one aligned frame, the
visible one displaced by a known (ddx, ddy) — both are clean crops, nothing is padded
or warped, so the only way to the label is matching the two images. (align_v1 warped
the thermal with border padding and learned to read the offset off the smeared edge.)

Validation also reruns every sample with the visible of another sample: a net that
looks at the visible does far worse there; one that doesn't scores the same.

A scale net (ScaleSearchAlignNet, v5) also gets the visible footprint's size over the
thermal window's as a label, ln s within ±(srange − 0.01); the others see s in 0.97–1.03
as plain jitter. --init warm-starts from another checkpoint (matching weights only).

  python scripts/train_align.py --pairs /content/pairs --arch search --out /content/exp/align_v3_search
"""
import argparse, json, os, sys, time
import cv2
import numpy as np
import torch
import torch.nn.functional as F

WT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, WT)
from guided.align_net import ARCHS, ScaleSearchAlignNet, make, margins, v_size

T_SIZE = (40, 30)      # cv2 dsize (w, h)


class PairsAlignDataset(torch.utils.data.Dataset):
    """v_size: the visible input's (h, w); mx, my: how far the visible window reaches past
    the footprint on each side, in footprint fractions (0: the footprint itself, as
    CorrAlignNet takes it); lx, ly: the largest label. Half the samples keep the label
    within ±0.08 — most real residuals are small. ls: the largest |ln s| label (0: s is
    unlabelled jitter in 0.97–1.03); half the samples keep it within ±0.02."""

    def __init__(self, pairs_root, kinds, length, v_size=(60, 80), mx=0.0, my=0.0, lx=0.15, ly=0.15,
                 ls=0.0, seed=None, augment=True):
        self.length, self.seed, self.augment, self.ls = length, seed, augment, ls
        self.v_dsize = (v_size[1], v_size[0])
        self.mx, self.my, self.lx, self.ly = mx, my, lx, ly
        idx = json.load(open(os.path.join(pairs_root, 'index.json')))
        self.sets = []
        for key, e in sorted(idx.items()):
            tp = os.path.join(pairs_root, f'{key}_t.npy')
            if e['kind'] not in kinds or not os.path.exists(tp):
                continue
            T = np.load(tp, mmap_mode='r')
            V = np.load(os.path.join(pairs_root, f'{key}_v.npy'), mmap_mode='r')
            if T.shape[2] >= 320 and T.shape == V.shape:
                self.sets.append((key, T, V))
        sizes = np.array([s[1].shape[0] for s in self.sets], float)
        self.p = np.sqrt(sizes) / np.sqrt(sizes).sum()

    def __len__(self):
        return self.length

    def _windows(self, rng, H, W):
        """Thermal window, visible window, and the labels: where the thermal window's centre
        sits from the footprint's centre (= the visible window's), in footprint fractions,
        and ln(footprint / thermal window)."""
        gx, gy = 1 + 2 * self.mx, 1 + 2 * self.my
        smax = max(1.03, float(np.exp(self.ls)))
        hi = min(0.75, 0.99 / (smax * gx), H / W / (0.75 * smax * gy))
        while True:
            cw = int(rng.uniform(0.3, max(hi, 0.31)) * W)
            ch = int(round(cw * 0.75))
            if self.ls:
                s = float(np.exp(rng.uniform(-1, 1) * (0.02 if rng.random() < 0.5 else self.ls)))
            else:
                s = rng.uniform(0.97, 1.03)
            ws, hs = int(round(cw * s * gx)), int(round(ch * s * gy))
            if ws > W or hs > H:
                continue
            fw, fh = ws / gx, hs / gy                     # the footprint, as the window has it
            k = 0.08 if rng.random() < 0.5 else 1.0
            ddx = rng.uniform(-1, 1) * min(self.lx, k)
            ddy = rng.uniform(-1, 1) * min(self.ly, k)
            xs, ys = int(rng.integers(0, W - ws + 1)), int(rng.integers(0, H - hs + 1))
            xt = int(round(xs + ws / 2 + ddx * fw - cw / 2))
            yt = int(round(ys + hs / 2 + ddy * fh - ch / 2))
            if 0 <= xt <= W - cw and 0 <= yt <= H - ch:
                # the label is the scale the crops really have (rounding)
                return ((xt, yt, cw, ch), (xs, ys, ws, hs),
                        (xt + cw / 2 - xs - ws / 2) / fw, (yt + ch / 2 - ys - hs / 2) / fh,
                        float(np.log(np.sqrt(fw * fh / (cw * ch)))))

    def __getitem__(self, i):
        seed = self.seed + i if self.seed is not None else (torch.initial_seed() + i * 7919) % 2 ** 63
        rng = np.random.default_rng(seed)
        _, T, V = self.sets[rng.choice(len(self.sets), p=self.p)]
        k = rng.integers(T.shape[0])
        H, W = T.shape[1:]
        (xt, yt, cw, ch), (xv, yv, vw, vh), ddx, ddy, lns = self._windows(rng, H, W)
        t = cv2.resize(np.ascontiguousarray(T[k, yt:yt + ch, xt:xt + cw]), T_SIZE,
                       interpolation=cv2.INTER_AREA).astype(np.float32) / 255
        v = cv2.resize(np.ascontiguousarray(V[k, yv:yv + vh, xv:xv + vw]), self.v_dsize,
                       interpolation=cv2.INTER_AREA).astype(np.float32) / 255
        if rng.random() < 0.5:
            t, v, ddx = t[:, ::-1], v[:, ::-1], -ddx
        if rng.random() < 0.5:
            t, v, ddy = t[::-1], v[::-1], -ddy
        if self.augment:
            lo = np.percentile(t, rng.uniform(0, 5)); hi = np.percentile(t, rng.uniform(95, 100))
            t = np.clip((t - lo) / max(hi - lo, 1e-3), 0, 1) ** rng.uniform(0.7, 1.4)
            if rng.random() < 0.5:
                t = cv2.GaussianBlur(np.ascontiguousarray(t), (0, 0), rng.uniform(0.4, 1.0))
            t = t + rng.normal(0, rng.uniform(0, 0.04), t.shape)
            v = np.clip(v, 0, 1) ** rng.uniform(0.5, 1.5) + rng.normal(0, rng.uniform(0, 0.03), v.shape)
        t = torch.from_numpy(np.ascontiguousarray(t, np.float32))[None]
        v = torch.from_numpy(np.ascontiguousarray(v, np.float32))[None]
        return t, v, torch.tensor([ddx, ddy, lns], dtype=torch.float32)


def loss_fn(out, y, scale, sw=1.0):
    """L1 on the shift; a scale net also on ln s (its 4th output), weighted sw."""
    l = F.l1_loss(out[:, :2], y[:, :2])
    return l + sw * F.l1_loss(out[:, 3], y[:, 2]) if scale else l


@torch.no_grad()
def validate(model, loader, device):
    """Mean |error| of the shift (real / visible-shuffled / predict-zero), and of ln s
    (real / predict-zero; NaN for a shift-only net)."""
    model.eval()
    scale = isinstance(model, ScaleSearchAlignNet)
    real = shuf = zero = n = sr = sz = 0.0
    for t, v, y in loader:
        t, v, y = t.to(device), v.to(device), y.to(device)
        o = model(t, v)
        real += F.l1_loss(o[:, :2], y[:, :2], reduction='sum').item()
        shuf += F.l1_loss(model(t, v.roll(1, 0))[:, :2], y[:, :2], reduction='sum').item()
        zero += y[:, :2].abs().sum().item()
        n += y[:, :2].numel()
        if scale:
            sr += F.l1_loss(o[:, 3], y[:, 2], reduction='sum').item()
            sz += y[:, 2].abs().sum().item()
    model.train()
    m = n / 2
    return real / n, shuf / n, zero / n, (sr / m if scale else float('nan')), (sz / m if scale else float('nan'))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--pairs', required=True, help='prepare_pairs.py output (index.json + *.npy)')
    ap.add_argument('--arch', default='corr', choices=sorted(ARCHS))
    ap.add_argument('--out', required=True)
    ap.add_argument('--iters', type=int, default=20000)
    ap.add_argument('--lr', type=float, default=1e-3)
    ap.add_argument('--batch', type=int, default=32)
    ap.add_argument('--workers', type=int, default=2)
    ap.add_argument('--init', help='checkpoint to warm-start from (weights whose names match)')
    ap.add_argument('--sw', type=float, default=1.0, help='scale nets: weight of the ln s loss')
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    device = 'cuda' if torch.cuda.is_available() else 'cpu'

    model = make(a.arch).to(device)
    if a.init:
        r = model.load_state_dict(torch.load(a.init, map_location=device)['model'], strict=False)
        print('init from', a.init, ' new:', r.missing_keys, ' dropped:', r.unexpected_keys)
    scale = isinstance(model, ScaleSearchAlignNet)
    mx, my = margins(model)
    # labels up to half a cell short of the search's edge; 0.15 for the footprint-fed nets
    lx, ly = ((model.rx - 0.5) / model.fw, (model.ry - 0.5) / model.fh) if mx else (0.15, 0.15)
    geo = dict(v_size=v_size(model), mx=mx, my=my, lx=lx, ly=ly, ls=model.srange - 0.01 if scale else 0.0)
    print('geometry', geo)
    ds = PairsAlignDataset(a.pairs, ('train',), a.iters * a.batch, **geo)
    vs = PairsAlignDataset(a.pairs, ('test',), 1024, seed=12345, augment=False, **geo)
    print('train sets', [s[0] for s in ds.sets], ' val sets', [s[0] for s in vs.sets])
    loader = torch.utils.data.DataLoader(ds, batch_size=a.batch, num_workers=a.workers, drop_last=True,
                                         pin_memory=device == 'cuda', persistent_workers=True)
    vloader = torch.utils.data.DataLoader(vs, batch_size=64, num_workers=a.workers)

    print(f'{a.arch}: {sum(p.numel() for p in model.parameters()):,} params  device={device}')
    opt = torch.optim.AdamW(model.parameters(), lr=a.lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, a.iters)
    t0 = time.time(); it = 0; run = 0.0
    for t, v, y in loader:
        t, v, y = t.to(device), v.to(device), y.to(device)
        loss = loss_fn(model(t, v), y, scale, a.sw)
        opt.zero_grad(); loss.backward(); opt.step(); sched.step()
        it += 1
        run = loss.item() if it == 1 else 0.98 * run + 0.02 * loss.item()
        if it % 500 == 0 or it == 1:
            print(f'it {it:5d} lr {sched.get_last_lr()[0]:.2e} train {run:.4f} | {time.time() - t0:.0f}s', flush=True)
        if it % 2000 == 0 or it == a.iters:
            r, s, z, sr, sz = validate(model, vloader, device)
            print(f'   val real {r:.4f}  visible-shuffled {s:.4f}  predict-zero {z:.4f}'
                  + (f'  | scale real {sr:.4f}  predict-zero {sz:.4f}' if scale else ''), flush=True)
            torch.save({'model': model.state_dict(), 'it': it, 'arch': a.arch}, os.path.join(a.out, 'latest.pth'))
        if it >= a.iters:
            break
    torch.save({'model': model.state_dict(), 'it': it, 'arch': a.arch}, os.path.join(a.out, 'align_net.pth'))
    print(f'saved → {a.out}/align_net.pth', flush=True)


if __name__ == '__main__':
    main()
