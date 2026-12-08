"""Train TinyAlignNet: predict (ddx, ddy, dinvZ) residual from thermal+visible.

Two supervision signals, mixed:
  1. photometric (self-supervised): warp thermal by (calib + ΔΔ) → minimise
     edge-weighted MAE vs visible.  Works on any (t, v, calib) pair.
  2. teacher flow (optional): mean of GuidedLite S's f1 field gives a global
     offset target — provides a sharper gradient during early training.

Usage (photometric only, on dump frames):
  python fusion_train/scripts/train_align.py \
      --dump /tmp/.../dump7/fusion_dump \
      --out runs/align_v1

Usage with teacher flow:
  python fusion_train/scripts/train_align.py \
      --dump /tmp/.../dump7/fusion_dump \
      --teacher fusion_train/runs/c6_S_ft/ema_0020000.pth \
      --out runs/align_v1

For longer training with the LLVIP dataset (the same pairs GuidedLite uses):
  python fusion_train/scripts/train_align.py \
      --llvip /path/to/LLVIP \
      --out runs/align_v1
"""
import argparse, json, glob, os, sys, time
import numpy as np
import torch
import torch.nn.functional as F

WT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, WT + '/fusion_train')
from guided.align_net import TinyAlignNet, warp_thermal_to_visible, photometric_loss


# ─── dump dataset ─────────────────────────────────────────────────────────────

class DumpDataset(torch.utils.data.Dataset):
    """Frames from a fusion dump zip (extracted).  Each frame has:
      - .ai_t.f32  : thermal input (net_h × net_w, float32, 0–1)
      - .ai_v.u8   : visible input (4·net_h × 4·net_w, uint8, 0–255)
      - .json      : calibration (dx, dy, invZ, zoom)
    Only frames where ai.kept==True are used (the network actually ran).
    """
    def __init__(self, dump_dir, t_size=(30, 40), v_size=(60, 80)):
        self.t_size = t_size   # (H, W)
        self.v_size = v_size
        self.items = []
        for js in sorted(glob.glob(os.path.join(dump_dir, 'fd_*.json'))):
            d = json.load(open(js))
            ai = d.get('ai', {})
            if not ai.get('kept'):
                continue
            stem = js[:-5]
            self.items.append({
                'stem': stem,
                'net_h': ai['net_h'], 'net_w': ai['net_w'],
                'dx': d['dx'], 'dy': d['dy'],
                'invZ': d['invZ'], 'zoom': d['zoom'],
            })

    def __len__(self):
        return len(self.items)

    def __getitem__(self, idx):
        it = self.items[idx]
        h, w = it['net_h'], it['net_w']
        t = np.fromfile(it['stem'] + '.ai_t.f32', '<f4').reshape(h, w)
        v = np.fromfile(it['stem'] + '.ai_v.u8', np.uint8).reshape(4 * h, 4 * w).astype(np.float32) / 255.0
        t_t = torch.from_numpy(t)[None]  # (1, H, W)
        v_t = torch.from_numpy(v)[None]  # (1, 4H, 4W)
        # resize
        t_t = F.interpolate(t_t[None], size=self.t_size, mode='bilinear', align_corners=False)[0]
        v_t = F.interpolate(v_t[None], size=self.v_size, mode='bilinear', align_corners=False)[0]
        calib = torch.tensor([it['dx'], it['dy'], it['invZ'], it['zoom']], dtype=torch.float32)
        return t_t, v_t, calib


# ─── Pairs dataset (prepare_pairs.py output) ──────────────────────────────────

class PairsAlignDataset(torch.utils.data.Dataset):
    """Aligned thermal+visible pairs from prepare_pairs.py with synthetic global offsets.

    Training:
      1. Load a random 160-row crop from a 640-wide pair.
      2. Apply a random global shift (ddx, ddy) to the thermal.
      3. Downsample thermal → t_size, visible → v_size.
      4. Label = (ddx, ddy) the network must predict.
    """
    CROP_H = 160

    def __init__(self, pairs_root, t_size=(30, 40), v_size=(60, 80), length=50000):
        self.t_size = t_size
        self.v_size = v_size
        self.length = length
        idx = json.load(open(os.path.join(pairs_root, 'index.json')))
        self.sets = []
        for key, e in sorted(idx.items()):
            if e['kind'] != 'train':
                continue
            tp = os.path.join(pairs_root, f'{key}_t.npy')
            vp = os.path.join(pairs_root, f'{key}_v.npy')
            if not os.path.exists(tp):
                continue
            T = np.load(tp, mmap_mode='r')
            V = np.load(vp, mmap_mode='r')
            if T.shape[1] >= self.CROP_H and T.shape[2] == 640:
                self.sets.append((T, V))
        sizes = np.array([s[0].shape[0] for s in self.sets], float)
        self.p = np.sqrt(sizes) / np.sqrt(sizes).sum()

    def __len__(self):
        return self.length

    def __getitem__(self, i):
        rng = np.random.default_rng((torch.initial_seed() + i * 7919) % 2 ** 63)
        T, V = self.sets[rng.choice(len(self.sets), p=self.p)]
        k = rng.integers(T.shape[0])
        y = rng.integers(T.shape[1] - self.CROP_H + 1)
        t_crop = T[k, y:y + self.CROP_H].astype(np.float32)
        v_crop = V[k, y:y + self.CROP_H].astype(np.float32)
        if rng.random() < 0.5:
            t_crop = t_crop[:, ::-1]; v_crop = v_crop[:, ::-1]
        if rng.random() < 0.5:
            t_crop = t_crop[::-1];   v_crop = v_crop[::-1]
        t_t = torch.from_numpy(np.ascontiguousarray(t_crop))[None]
        v_t = torch.from_numpy(np.ascontiguousarray(v_crop))[None]
        # synthetic global offset: ±15 % of normalised coords
        ddx = float(rng.uniform(-0.15, 0.15))
        ddy = float(rng.uniform(-0.15, 0.15))
        gx = torch.linspace(-1 + ddx * 2, 1 + ddx * 2, t_t.shape[-1])
        gy = torch.linspace(-1 + ddy * 2, 1 + ddy * 2, t_t.shape[-2])
        grid_y, grid_x = torch.meshgrid(gy, gx, indexing='ij')
        grid = torch.stack([grid_x, grid_y], -1)[None]
        t_shifted = F.grid_sample(t_t[None] / 255.0, grid,
                                  padding_mode='border', align_corners=True)[0]
        t_ds = F.interpolate(t_shifted[None], size=self.t_size, mode='bilinear', align_corners=False)[0]
        v_ds = F.interpolate(v_t[None] / 255.0, size=self.v_size, mode='bilinear', align_corners=False)[0]
        calib = torch.zeros(4)
        label = torch.tensor([ddx, ddy, 0.0], dtype=torch.float32)
        return t_ds, v_ds, calib, label


# ─── optional teacher (GuidedLite S flow mean) ────────────────────────────────

def load_teacher(ck_path):
    import argparse as _ap, sys
    sys.path.insert(0, WT + '/fusion_train')
    from guided.model import make_net
    ns = _ap.Namespace(arch='lite', bf=None, nb=None, corr_ry=15, corr_rx=None,
                        beta0=10.0, match_edges=1, sarg='neutral')
    net = make_net(ns).eval()
    st = torch.load(ck_path, map_location='cpu')
    net.load_state_dict(st.get('ema', st) if isinstance(st, dict) and 'ema' in st else st)
    return net


@torch.no_grad()
def teacher_global_flow(teacher, t_full, v_full):
    """Run teacher on full-res inputs, return mean flow (B, 2) in thermal px."""
    sys.path.insert(0, WT + '/fusion_train')
    from guided.model import GuidedLite
    from guided.align_net import _run_teacher
    _, _, (f4, f1) = teacher(t_full, v_full, with_flows=True)
    # f1: (B, 2, H, W) in thermal px; average → global (B, 2)
    return f1.mean((-2, -1))   # (B, 2): [flow_x, flow_y]


# ─── training loop ─────────────────────────────────────────────────────────────

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--dump', help='extracted dump directory (fd_*.json + *.f32 + *.u8)')
    ap.add_argument('--pairs', help='prepare_pairs.py output root (index.json + *.npy) — preferred')
    ap.add_argument('--teacher', help='GuidedLite S checkpoint for flow supervision')
    ap.add_argument('--out', required=True)
    ap.add_argument('--iters', type=int, default=15000)
    ap.add_argument('--lr', type=float, default=1e-3)
    ap.add_argument('--batch', type=int, default=32)
    ap.add_argument('--w-teacher', type=float, default=0.3, help='weight on teacher loss')
    ap.add_argument('--t-size', default='30,40')
    ap.add_argument('--v-size', default='60,80')
    a = ap.parse_args()

    t_size = tuple(int(x) for x in a.t_size.split(','))
    v_size = tuple(int(x) for x in a.v_size.split(','))
    os.makedirs(a.out, exist_ok=True)
    device = 'cuda' if torch.cuda.is_available() else 'cpu'

    # datasets — pairs (supervised, preferred) or dump (photometric, fallback)
    datasets = []
    if a.pairs:
        ds = PairsAlignDataset(a.pairs, t_size=t_size, v_size=v_size, length=a.iters * a.batch)
        print(f'pairs: {len(ds.sets)} sets, synthetic offsets')
        datasets.append(ds)
    if a.dump and not datasets:
        ds = DumpDataset(a.dump, t_size=t_size, v_size=v_size)
        print(f'dump: {len(ds)} kept frames')
        datasets.append(ds)
    if not datasets:
        print('ERROR: provide --pairs or --dump'); sys.exit(1)

    combined = torch.utils.data.ConcatDataset(datasets) if len(datasets) > 1 else datasets[0]
    loader = torch.utils.data.DataLoader(combined, batch_size=a.batch, shuffle=True,
                                         num_workers=2, drop_last=True, pin_memory=(device=='cuda'))

    teacher = load_teacher(a.teacher) if a.teacher else None

    model = TinyAlignNet().to(device)
    print(f'TinyAlignNet: {sum(p.numel() for p in model.parameters()):,} params  device={device}')
    opt = torch.optim.AdamW(model.parameters(), lr=a.lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, a.iters)

    it = 0
    t0 = time.time()
    loss_sup_v = loss_photo_v = 0.0
    while it < a.iters:
        for batch in loader:
            if it >= a.iters:
                break
            if len(batch) == 3:
                t_b, v_b, calib = [x.to(device) for x in batch]
                label = None
            else:
                t_b, v_b, calib, label = [x.to(device) for x in batch]

            reg_dx   = calib[:, 0]
            reg_dy   = calib[:, 1]
            reg_invZ = calib[:, 2]
            reg_zoom = calib[:, 3].clamp(min=0.5)

            pred = model(t_b, v_b)       # (B, 3)
            ddx   = pred[:, 0]
            ddy   = pred[:, 1]
            dinvZ = pred[:, 2]

            loss = torch.tensor(0.0, device=device)

            # supervised label (synthetic pairs — primary signal)
            loss_sup_v = 0.0
            if label is not None:
                loss_sup_v = F.l1_loss(pred[:, :2], label[:, :2]).item()
                loss = loss + F.l1_loss(pred[:, :2], label[:, :2])

            # photometric loss (dump frames — secondary / no-pairs fallback)
            loss_photo_v = 0.0
            if label is None:
                warped, mask = warp_thermal_to_visible(
                    t_b, reg_dx, reg_dy, reg_zoom, reg_invZ,
                    ddx, ddy, dinvZ,
                    field_w=t_size[1], field_h=t_size[0],
                    vis_w=v_size[1], vis_h=v_size[0])
                lp = photometric_loss(warped, mask, v_b)
                loss_photo_v = lp.item()
                loss = loss + lp

            # small regulariser
            loss = loss + 1e-3 * (ddx.pow(2) + ddy.pow(2) + dinvZ.pow(2)).mean()

            opt.zero_grad(); loss.backward(); opt.step(); sched.step()
            it += 1

            if it % 500 == 0 or it == 1:
                elapsed = time.time() - t0
                print(f'it {it:5d} lr {sched.get_last_lr()[0]:.2e} '
                      f'sup {loss_sup_v:.4f} photo {loss_photo_v:.4f} loss {loss.item():.4f} '
                      f'pred (ddx={ddx.mean().item():.3f} ddy={ddy.mean().item():.3f}) | {elapsed:.0f}s')
                sys.stdout.flush()

    ck = {'model': model.state_dict(), 'it': it}
    torch.save(ck, os.path.join(a.out, 'align_net.pth'))
    print(f'saved → {a.out}/align_net.pth')

    # quick export to torchscript for validation
    model.eval()
    ex = torch.jit.trace(model, (torch.zeros(1, 1, *t_size), torch.zeros(1, 1, *v_size)))
    ex.save(os.path.join(a.out, 'align_net.pt'))
    print(f'torchscript → {a.out}/align_net.pt')


if __name__ == '__main__':
    main()
