"""Train GuidedSR (PLAN_WIDE_COLORIZE.md, stage C) on the packed pairs from prepare_pairs.py.

Batches: random B×B crops of aligned pairs (flips / transposes), turned on the GPU into
(sensor field, visible crop, GT, target flow, valid) by guided.synth.make_batch.
Training is resumable: <out>/latest.pth holds net, EMA, optimiser and the iteration; run the same
command again after a lost VM (with the checkpoint copied back) and it continues.

Validation (EMA weights) on a fixed set — CIDIS val plus the first images of M3FD test — with the
global shift fixed per sample at 0 / 5 / 10 / 20 field px: masked PSNR of the field against the GT
for the network, for "no correction" (the sensor field upscaled bicubically where the calibration
put it — the app today) and for "oracle" (the sensor field moved by the true flow, then bicubic),
and the flow error (EPE, field px). Lines go to <out>/val.jsonl; <out>/samples/<iter>.jpg shows
wide-style composites: visible | no correction | network | GT.

usage: train_guided.py --pairs /content/pairs --out /content/exp/guided_v1 [--iters 200000]
                       [--batch 16] [--crop 256] [--lr 2e-4] [--val-every 2000] [--device cuda]
"""
import argparse, json, math, os, sys, time

import cv2
import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
from guided.losses import guided_loss, psnr_masked  # noqa: E402
from guided.model import GuidedSR, count_macs  # noqa: E402
from guided.synth import big_crop, make_batch  # noqa: E402

SHIFTS = (0.0, 5.0, 10.0, 20.0)


def load_sets(root, kinds):
    idx = json.load(open(os.path.join(root, 'index.json')))
    out = []
    for key, e in sorted(idx.items()):
        if e['kind'] in kinds:
            out.append((key, np.load(os.path.join(root, f'{key}_t.npy'), mmap_mode='r'),
                        np.load(os.path.join(root, f'{key}_v.npy'), mmap_mode='r')))
    return out


class Crops(torch.utils.data.Dataset):
    """Endless random crops; sets drawn ∝ sqrt(size) so the big ones do not drown the rest."""

    def __init__(self, root, B, length=10 ** 9):
        self.sets = [s for s in load_sets(root, ('train',)) if min(s[1].shape[1:]) >= B]
        n = np.array([len(s[1]) for s in self.sets], np.float64)
        self.p = np.sqrt(n) / np.sqrt(n).sum()
        self.B, self.length = B, length

    def __len__(self):
        return self.length

    def __getitem__(self, i):
        rng = np.random.default_rng((torch.initial_seed() + i * 7919) % 2 ** 63)
        _, T, V = self.sets[rng.choice(len(self.sets), p=self.p)]
        k = rng.integers(len(T))
        H, W = T.shape[1:]
        y, x = rng.integers(H - self.B + 1), rng.integers(W - self.B + 1)
        pair = np.stack([T[k, y:y + self.B, x:x + self.B], V[k, y:y + self.B, x:x + self.B]])
        if rng.random() < 0.5:
            pair = pair[:, :, ::-1]
        if rng.random() < 0.5:
            pair = pair[:, ::-1]
        if rng.random() < 0.5:
            pair = pair.transpose(0, 2, 1)
        return torch.from_numpy(np.ascontiguousarray(pair))


def val_set(root, B, n_m3fd=100):
    crops = []
    for key, T, V in load_sets(root, ('val', 'test')):
        if not (key.startswith('cidis_val') or key.startswith('m3fd_test')):
            continue
        H, W = T.shape[1:]
        if min(H, W) < B:
            continue
        n = len(T) if key.startswith('cidis') else min(n_m3fd, len(T))
        y, x = (H - B) // 2, (W - B) // 2
        for k in range(n):
            crops.append(np.stack([T[k, y:y + B, x:x + B], V[k, y:y + B, x:x + B]]))
    return torch.from_numpy(np.stack(crops)) if crops else None


def composite(vis, field, strength=0.7):
    """Wide-style view: grey visible with the coloured thermal blended in (composeWide)."""
    g = (vis.clamp(0, 1) * 255).byte().cpu().numpy()
    f = (field.clamp(0, 1) * 255).byte().cpu().numpy()
    c = cv2.applyColorMap(f, cv2.COLORMAP_INFERNO).astype(np.float32)
    base = cv2.cvtColor(g, cv2.COLOR_GRAY2BGR).astype(np.float32)
    return (base * (1 - strength) + c * strength).astype(np.uint8)


@torch.no_grad()
def validate(net, vals, S, dev, it, out, amp_dtype):
    net.eval()
    res = {s: {'net': [], 'nocorr': [], 'oracle': [], 'epe': []} for s in SHIFTS}
    rows = []
    bs = 16
    for i0 in range(0, len(vals), bs):
        pair = vals[i0:i0 + bs].to(dev).float() / 255
        gen = torch.Generator(device=dev).manual_seed(1234 + i0)
        sh = torch.tensor([SHIFTS[(i0 + j) % len(SHIFTS)] for j in range(len(pair))], device=dev)
        bt = make_batch(pair[:, :1], pair[:, 1:], S, gen=gen, shift_override=sh)
        with torch.autocast(dev.type, dtype=amp_dtype, enabled=amp_dtype is not None):
            field, _, flows = net(bt['lr'], bt['vis'], with_flows=True)
        field = field.float()
        m = F.interpolate(bt['valid'], scale_factor=4.0, mode='nearest')
        nocorr = F.interpolate(bt['lr'], scale_factor=4.0, mode='bicubic', align_corners=False)
        oracle = F.interpolate(net.warp(bt['lr'], bt['flow']), scale_factor=4.0, mode='bicubic',
                               align_corners=False)
        p_net = psnr_masked(field.clamp(0, 1), bt['gt'], m)
        p_no = psnr_masked(nocorr.clamp(0, 1), bt['gt'], m)
        p_or = psnr_masked(oracle.clamp(0, 1), bt['gt'], m)
        epe = ((flows[-1].float() - bt['flow']).norm(dim=1, keepdim=True) * bt['valid']).sum((1, 2, 3)) \
            / bt['valid'].sum((1, 2, 3)).clamp_min(1)
        for j in range(len(pair)):
            s = float(sh[j])
            res[s]['net'].append(float(p_net[j]))
            res[s]['nocorr'].append(float(p_no[j]))
            res[s]['oracle'].append(float(p_or[j]))
            res[s]['epe'].append(float(epe[j]))
        if i0 == 0:
            for j in range(min(4, len(pair))):
                v = bt['vis'][j, 0]
                rows.append(np.hstack([cv2.cvtColor((v.clamp(0, 1) * 255).byte().cpu().numpy(), cv2.COLOR_GRAY2BGR),
                                       composite(v, nocorr[j, 0]), composite(v, field[j, 0]),
                                       composite(v, bt['gt'][j, 0])]))
    summary = {'iter': it}
    for s, d in res.items():
        if d['net']:
            summary[f's{int(s)}'] = {k: round(float(np.mean(x)), 3) for k, x in d.items()}
    os.makedirs(os.path.join(out, 'samples'), exist_ok=True)
    if rows:
        cv2.imwrite(os.path.join(out, 'samples', f'{it:07d}.jpg'), np.vstack(rows), [cv2.IMWRITE_JPEG_QUALITY, 85])
    with open(os.path.join(out, 'val.jsonl'), 'a') as f:
        f.write(json.dumps(summary) + '\n')
    net.train()
    return summary


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--pairs', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--iters', type=int, default=200000)
    ap.add_argument('--batch', type=int, default=16)
    ap.add_argument('--crop', type=int, default=256)
    ap.add_argument('--lr', type=float, default=2e-4)
    ap.add_argument('--warmup', type=int, default=1000)
    ap.add_argument('--val-every', type=int, default=2000)
    ap.add_argument('--save-every', type=int, default=2000)
    ap.add_argument('--log-every', type=int, default=50)
    ap.add_argument('--workers', type=int, default=min(8, os.cpu_count() or 2))
    ap.add_argument('--device', default='cuda' if torch.cuda.is_available() else 'cpu')
    ap.add_argument('--bf', type=int, default=48)
    ap.add_argument('--nb', type=int, default=8)
    ap.add_argument('--corr', type=int, default=6, help='cost-volume radius at /4 (0 = none)')
    ap.add_argument('--w-flow', type=float, default=0.2)
    ap.add_argument('--w-tex', type=float, default=0.5)
    ap.add_argument('--val-n', type=int, default=0, help='cap the validation crops (tests)')
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    dev = torch.device(a.device)
    torch.backends.cuda.matmul.allow_tf32 = True
    torch.backends.cudnn.allow_tf32 = True
    torch.backends.cudnn.benchmark = True
    amp_dtype = None
    if dev.type == 'cuda':
        amp_dtype = torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16
    log = open(os.path.join(a.out, 'train_log.txt'), 'a', buffering=1)

    def say(*x):
        msg = time.strftime('%H:%M:%S ') + ' '.join(str(y) for y in x)
        print(msg, file=log)
        print(msg, flush=True)

    S, B = a.crop, big_crop(a.crop)
    net = GuidedSR(bf=a.bf, nb=a.nb, corr_r=a.corr).to(dev)
    ema = GuidedSR(bf=a.bf, nb=a.nb, corr_r=a.corr).to(dev).eval()
    ema.load_state_dict(net.state_dict())
    for p in ema.parameters():
        p.requires_grad_(False)
    opt = torch.optim.AdamW(net.parameters(), lr=a.lr, betas=(0.9, 0.99), weight_decay=1e-4)
    scaler = torch.amp.GradScaler('cuda', enabled=amp_dtype == torch.float16)
    it = 0
    ck = os.path.join(a.out, 'latest.pth')
    if os.path.exists(ck):
        st = torch.load(ck, map_location=dev)
        net.load_state_dict(st['net'])
        ema.load_state_dict(st['ema'])
        opt.load_state_dict(st['opt'])
        it = st['iter']
        say(f'resumed at {it}')
    say(f'params {sum(p.numel() for p in net.parameters()) / 1e3:.0f} k, '
        f'{count_macs(GuidedSR(bf=a.bf, nb=a.nb, corr_r=a.corr)) / 1e9:.2f} GMAC at 160x120, crop {S} (big {B}), '
        f'device {dev}, amp {amp_dtype}')

    data = Crops(a.pairs, B)
    say('train sets', {k: len(t) for k, t, _ in data.sets})
    vals = val_set(a.pairs, B)
    if vals is not None and a.val_n:
        vals = vals[:a.val_n]
    say('val crops', 0 if vals is None else len(vals))
    loader = torch.utils.data.DataLoader(data, batch_size=a.batch, num_workers=a.workers,
                                         pin_memory=dev.type == 'cuda', drop_last=True,
                                         persistent_workers=a.workers > 0)
    t0, seen, run = time.time(), 0, {}
    for pair in loader:
        if it >= a.iters:
            break
        lr = a.lr * min(1.0, (it + 1) / a.warmup) * 0.5 * (1 + math.cos(math.pi * it / a.iters))
        for g in opt.param_groups:
            g['lr'] = lr
        pair = pair.to(dev, non_blocking=True).float() / 255
        with torch.no_grad():
            bt = make_batch(pair[:, :1], pair[:, 1:], S)
        with torch.autocast(dev.type, dtype=amp_dtype, enabled=amp_dtype is not None):
            field, _, flows = net(bt['lr'], bt['vis'], with_flows=True)
        loss, parts = guided_loss(field.float(), [f.float() for f in flows], bt,
                                  w_flow=a.w_flow, w_tex=a.w_tex)
        opt.zero_grad(set_to_none=True)
        scaler.scale(loss).backward()
        scaler.unscale_(opt)
        torch.nn.utils.clip_grad_norm_(net.parameters(), 1.0)
        scaler.step(opt)
        scaler.update()
        with torch.no_grad():
            d = min(0.999, (1 + it) / (10 + it))
            for pe, pn in zip(ema.parameters(), net.parameters()):
                pe.mul_(d).add_(pn.detach(), alpha=1 - d)
        it += 1
        seen += 1
        for k, v in parts.items():
            run[k] = run.get(k, 0.0) + v
        if it % a.log_every == 0 or it == 1:
            n = max(seen, 1)
            say(f'it {it} lr {lr:.2e} ' + ' '.join(f'{k} {v / n:.4f}' for k, v in run.items())
                + f' | {seen / (time.time() - t0):.2f} it/s')
            t0, seen, run = time.time(), 0, {}
        if it % a.save_every == 0 or it == a.iters:
            torch.save({'net': net.state_dict(), 'ema': ema.state_dict(), 'opt': opt.state_dict(),
                        'iter': it, 'args': vars(a)}, ck + '.tmp')
            os.replace(ck + '.tmp', ck)
            torch.save(ema.state_dict(), os.path.join(a.out, f'ema_{it:07d}.pth'))
        if vals is not None and (it % a.val_every == 0 or it == a.iters):
            say('val', json.dumps(validate(ema, vals, S, dev, it, a.out, amp_dtype)))
    say('DONE', it)


if __name__ == '__main__':
    main()
