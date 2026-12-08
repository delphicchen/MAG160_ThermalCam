"""Train an alignment residual net (guided/align_net.py) on aligned thermal+visible pairs.

Each sample cuts a thermal window and a visible window from one aligned frame, the
visible one displaced by a known (ddx, ddy) — both are clean crops, nothing is padded
or warped, so the only way to the label is matching the two images. (align_v1 warped
the thermal with border padding and learned to read the offset off the smeared edge.)

Validation also reruns every sample with the visible of another sample: a net that
looks at the visible does far worse there; one that doesn't scores the same.

  python scripts/train_align.py --pairs /content/pairs --arch corr --out /content/exp/align_v2_corr
"""
import argparse, json, os, sys, time
import cv2
import numpy as np
import torch
import torch.nn.functional as F

WT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, WT)
from guided.align_net import make

T_SIZE = (40, 30)      # cv2 dsize (w, h)
V_SIZE = (80, 60)


class PairsAlignDataset(torch.utils.data.Dataset):
    MAX_OFF = 0.15

    def __init__(self, pairs_root, kinds, length, seed=None, augment=True):
        self.length, self.seed, self.augment = length, seed, augment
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
        while True:
            cw = int(rng.uniform(0.3, 0.75) * W)
            ch = int(round(cw * 0.75))
            s = rng.uniform(0.97, 1.03)
            vw, vh = int(round(cw * s)), int(round(ch * s))
            ox, oy = rng.uniform(-self.MAX_OFF, self.MAX_OFF, 2) * (cw, ch)
            # visible window's offset from the thermal one: centre moved back by (ox, oy)
            rx = cw / 2 - ox - vw / 2
            ry = ch / 2 - oy - vh / 2
            xlo, xhi = max(0, -rx), min(W - cw, W - vw - rx)
            ylo, yhi = max(0, -ry), min(H - ch, H - vh - ry)
            if xhi >= xlo and yhi >= ylo and ch <= H:
                xt, yt = int(rng.uniform(xlo, xhi)), int(rng.uniform(ylo, yhi))
                xv = min(max(int(round(xt + rx)), 0), W - vw)
                yv = min(max(int(round(yt + ry)), 0), H - vh)
                return (xt, yt, cw, ch), (xv, yv, vw, vh)

    def __getitem__(self, i):
        seed = self.seed + i if self.seed is not None else (torch.initial_seed() + i * 7919) % 2 ** 63
        rng = np.random.default_rng(seed)
        _, T, V = self.sets[rng.choice(len(self.sets), p=self.p)]
        k = rng.integers(T.shape[0])
        H, W = T.shape[1:]
        (xt, yt, cw, ch), (xv, yv, vw, vh) = self._windows(rng, H, W)
        # where the thermal window's centre lands inside the visible window, from its centre
        ddx = (xt + cw / 2 - xv) / vw - 0.5
        ddy = (yt + ch / 2 - yv) / vh - 0.5
        t = cv2.resize(np.ascontiguousarray(T[k, yt:yt + ch, xt:xt + cw]), T_SIZE,
                       interpolation=cv2.INTER_AREA).astype(np.float32) / 255
        v = cv2.resize(np.ascontiguousarray(V[k, yv:yv + vh, xv:xv + vw]), V_SIZE,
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
        return t, v, torch.tensor([ddx, ddy], dtype=torch.float32)


@torch.no_grad()
def validate(model, loader, device):
    model.eval()
    real = shuf = zero = n = 0.0
    for t, v, y in loader:
        t, v, y = t.to(device), v.to(device), y.to(device)
        real += F.l1_loss(model(t, v)[:, :2], y, reduction='sum').item()
        shuf += F.l1_loss(model(t, v.roll(1, 0))[:, :2], y, reduction='sum').item()
        zero += y.abs().sum().item()
        n += y.numel()
    model.train()
    return real / n, shuf / n, zero / n


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--pairs', required=True, help='prepare_pairs.py output (index.json + *.npy)')
    ap.add_argument('--arch', default='corr', choices=['tiny', 'corr'])
    ap.add_argument('--out', required=True)
    ap.add_argument('--iters', type=int, default=20000)
    ap.add_argument('--lr', type=float, default=1e-3)
    ap.add_argument('--batch', type=int, default=32)
    ap.add_argument('--workers', type=int, default=2)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    device = 'cuda' if torch.cuda.is_available() else 'cpu'

    ds = PairsAlignDataset(a.pairs, ('train',), a.iters * a.batch)
    vs = PairsAlignDataset(a.pairs, ('test',), 1024, seed=12345, augment=False)
    print('train sets', [s[0] for s in ds.sets], ' val sets', [s[0] for s in vs.sets])
    loader = torch.utils.data.DataLoader(ds, batch_size=a.batch, num_workers=a.workers, drop_last=True,
                                         pin_memory=device == 'cuda', persistent_workers=True)
    vloader = torch.utils.data.DataLoader(vs, batch_size=64, num_workers=a.workers)

    model = make(a.arch).to(device)
    print(f'{a.arch}: {sum(p.numel() for p in model.parameters()):,} params  device={device}')
    opt = torch.optim.AdamW(model.parameters(), lr=a.lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, a.iters)
    t0 = time.time(); it = 0; run = 0.0
    for t, v, y in loader:
        t, v, y = t.to(device), v.to(device), y.to(device)
        loss = F.l1_loss(model(t, v)[:, :2], y)
        opt.zero_grad(); loss.backward(); opt.step(); sched.step()
        it += 1
        run = loss.item() if it == 1 else 0.98 * run + 0.02 * loss.item()
        if it % 500 == 0 or it == 1:
            print(f'it {it:5d} lr {sched.get_last_lr()[0]:.2e} train {run:.4f} | {time.time() - t0:.0f}s', flush=True)
        if it % 2000 == 0 or it == a.iters:
            r, s, z = validate(model, vloader, device)
            print(f'   val real {r:.4f}  visible-shuffled {s:.4f}  predict-zero {z:.4f}', flush=True)
            torch.save({'model': model.state_dict(), 'it': it, 'arch': a.arch}, os.path.join(a.out, 'latest.pth'))
        if it >= a.iters:
            break
    torch.save({'model': model.state_dict(), 'it': it, 'arch': a.arch}, os.path.join(a.out, 'align_net.pth'))
    print(f'saved → {a.out}/align_net.pth', flush=True)


if __name__ == '__main__':
    main()
