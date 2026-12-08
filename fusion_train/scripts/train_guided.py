"""Train GuidedSR (PLAN_WIDE_COLORIZE.md, stage C) on the packed pairs from prepare_pairs.py.

Batches: whole frames (H rows × 640, the app's full field at 4×) of aligned pairs, flipped, the
batch turned 90° half of the time; guided.synth.make_batch turns them on the GPU into (sensor
field, visible crop, GT, target flow, valid).
Training is resumable: <out>/latest.pth holds net, EMA, optimiser and the iteration; run the same
command again after a lost VM (with the checkpoint copied back) and it continues.

Validation (EMA weights) on a fixed set — CIDIS val plus the first images of M3FD test — one
scenario per frame in turn: flat (no misregistration), shift6 / shift20 (calibration errors),
zoom8 (an 8 % zoom error), layers30 / layers60 (near objects in focus, the background 30 / 60 px
away by parallax). Per scenario: masked PSNR of the field against the GT for the network, for
"no correction" (the sensor field upscaled bicubically where the calibration put it — the app
today) and for "oracle" (the sensor field moved by the true flow, then bicubic; occluded
background drags it down), and the flow error (EPE, field px) next to the mean misregistration
(epe0). Lines go to <out>/val.jsonl; <out>/samples/<iter>.jpg shows wide-style composites:
visible | no correction | network | GT.

usage: train_guided.py --pairs /content/pairs --out /content/exp/guided_v3 [--iters 100000]
                       [--batch 8] [--lr 2e-4] [--val-every 2000] [--device cuda]
"""
import argparse, json, math, os, sys, time

import cv2
import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
from guided.losses import guided_loss, psnr_masked  # noqa: E402
from guided.model import ARCHS, GuidedSR, count_macs, make_net  # noqa: E402
from guided.synth import DEFAULTS, make_batch  # noqa: E402

_STILL = {'zoom_err': [0, 0], 'rot_deg': 0, 'shift_big_prob': 0, 'shift_small': [0, 0], 'af_sigma': 0,
          'af_big_prob': 0, 'field_prob': 0, 'ramp_prob_bg': 0, 'ramp_prob': 0, 'far_disp': [0, 0],
          'ref_near_prob': 1, 'no_vis_prob': 0}
SCENARIOS = {
    'flat': {**_STILL, 'layer_probs': [1, 0, 0, 0]},
    'shift6': {**_STILL, 'layer_probs': [1, 0, 0, 0], 'shift_big_prob': 1, 'shift_big': [6, 6]},
    'shift20': {**_STILL, 'layer_probs': [1, 0, 0, 0], 'shift_big_prob': 1, 'shift_big': [20, 20]},
    'zoom8': {**_STILL, 'layer_probs': [1, 0, 0, 0], 'zoom_err': [0.08, 0.08]},
    'layers30': {**_STILL, 'layer_probs': [0, 0, 1, 0], 'span': [(1, 30, 30)]},
    'layers60': {**_STILL, 'layer_probs': [0, 0, 0, 1], 'span': [(1, 60, 60)]},
}


def load_sets(root, kinds):
    idx = json.load(open(os.path.join(root, 'index.json')))
    out = []
    for key, e in sorted(idx.items()):
        if e['kind'] in kinds:
            out.append((key, np.load(os.path.join(root, f'{key}_t.npy'), mmap_mode='r'),
                        np.load(os.path.join(root, f'{key}_v.npy'), mmap_mode='r')))
    return out


class Frames(torch.utils.data.Dataset):
    """Endless random frames, FH rows of the 640-wide pairs (a random band of the taller sets);
    sets drawn ∝ sqrt(size) so the big ones do not drown the rest."""

    def __init__(self, root, FH, length=10 ** 9):
        self.sets = [s for s in load_sets(root, ('train',)) if s[1].shape[1] >= FH and s[1].shape[2] == 640]
        n = np.array([len(s[1]) for s in self.sets], np.float64)
        self.p = np.sqrt(n) / np.sqrt(n).sum()
        self.FH, self.length = FH, length

    def __len__(self):
        return self.length

    def __getitem__(self, i):
        rng = np.random.default_rng((torch.initial_seed() + i * 7919) % 2 ** 63)
        _, T, V = self.sets[rng.choice(len(self.sets), p=self.p)]
        k = rng.integers(len(T))
        y = rng.integers(T.shape[1] - self.FH + 1)
        pair = np.stack([T[k, y:y + self.FH], V[k, y:y + self.FH]])
        if rng.random() < 0.5:
            pair = pair[:, :, ::-1]
        if rng.random() < 0.5:
            pair = pair[:, ::-1]
        return torch.from_numpy(np.ascontiguousarray(pair))


def val_set(root, FH, n_m3fd=100):
    frames = []
    for key, T, V in load_sets(root, ('val', 'test')):
        if not (key.startswith('cidis_val') or key.startswith('m3fd_test')):
            continue
        H, W = T.shape[1:]
        if H < FH or W != 640:
            continue
        n = len(T) if key.startswith('cidis') else min(n_m3fd, len(T))
        y = (H - FH) // 2
        for k in range(n):
            frames.append(np.stack([T[k, y:y + FH], V[k, y:y + FH]]))
    return torch.from_numpy(np.stack(frames)) if frames else None


def composite(vis, field, strength=0.7):
    """Wide-style view: grey visible with the coloured thermal blended in (composeWide)."""
    g = (vis.clamp(0, 1) * 255).byte().cpu().numpy()
    f = (field.clamp(0, 1) * 255).byte().cpu().numpy()
    c = cv2.applyColorMap(f, cv2.COLORMAP_INFERNO).astype(np.float32)
    base = cv2.cvtColor(g, cv2.COLOR_GRAY2BGR).astype(np.float32)
    return (base * (1 - strength) + c * strength).astype(np.uint8)


@torch.no_grad()
def validate(net, vals, dev, it, out, amp_dtype):
    net.eval()
    names = list(SCENARIOS)
    res = {s: {'net': [], 'nocorr': [], 'oracle': [], 'epe': [], 'epe0': []} for s in names}
    rows = []
    bs = 4
    for i0 in range(0, len(vals), bs):
        sc = names[(i0 // bs) % len(names)]
        pair = vals[i0:i0 + bs].to(dev).float() / 255
        gen = torch.Generator(device=dev).manual_seed(1234 + i0)
        bt = make_batch(pair[:, :1], pair[:, 1:], opt=SCENARIOS[sc], gen=gen)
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
        vs = bt['valid'].sum((1, 2, 3)).clamp_min(1)
        epe = ((flows[-1].float() - bt['flow']).norm(dim=1, keepdim=True) * bt['valid']).sum((1, 2, 3)) / vs
        epe0 = (bt['flow'].norm(dim=1, keepdim=True) * bt['valid']).sum((1, 2, 3)) / vs
        for j in range(len(pair)):
            for k, x in (('net', p_net), ('nocorr', p_no), ('oracle', p_or), ('epe', epe), ('epe0', epe0)):
                res[sc][k].append(float(x[j]))
        if sc == 'layers60' and not rows:
            for j in range(min(3, len(pair))):
                v = bt['vis'][j, 0]
                rows.append(np.hstack([cv2.cvtColor((v.clamp(0, 1) * 255).byte().cpu().numpy(), cv2.COLOR_GRAY2BGR),
                                       composite(v, nocorr[j, 0]), composite(v, field[j, 0]),
                                       composite(v, bt['gt'][j, 0])]))
    summary = {'iter': it}
    for s, d in res.items():
        if d['net']:
            summary[s] = {k: round(float(np.mean(x)), 2) for k, x in d.items()}
    os.makedirs(os.path.join(out, 'samples'), exist_ok=True)
    if rows:
        sheet = cv2.resize(np.vstack(rows), None, fx=0.5, fy=0.5, interpolation=cv2.INTER_AREA)
        cv2.imwrite(os.path.join(out, 'samples', f'{it:07d}.jpg'), sheet, [cv2.IMWRITE_JPEG_QUALITY, 85])
    with open(os.path.join(out, 'val.jsonl'), 'a') as f:
        f.write(json.dumps(summary) + '\n')
    net.train()
    return summary


# after calibration most frames are nearly right: no layers, sub-pixel shift, a whisper of zoom
STILL_TRAIN = {'layer_probs': [1, 0, 0, 0], 'zoom_err': [0, 0.01], 'rot_deg': 0.2, 'shift_big_prob': 0,
               'shift_small': [0, 1.0], 'af_sigma': 0, 'af_big_prob': 0, 'field_prob': 0.3, 'field_lr': 0.5,
               'ramp_prob_bg': 0, 'far_disp': [0, 0]}


def curriculum(it, n):
    """Small misregistrations first, the full range after n steps: matching thermal to visible
    from scratch over ±60 px does not get going (2026-12-07); over a few px it does."""
    if not n:
        return None
    c = min(1.0, 0.2 + 0.8 * it / n)
    d = DEFAULTS
    return {'span': [(w, lo * c, hi * c) for w, lo, hi in d['span']],
            'shift_big': [d['shift_big'][0] * c, d['shift_big'][1] * c],
            'af_big': d['af_big'] * c, 'zoom_err': [0.0, d['zoom_err'][1] * c]}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--pairs', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--iters', type=int, default=200000)
    ap.add_argument('--batch', type=int, default=8)
    ap.add_argument('--frame-h', type=int, default=448, help='rows per frame (the 640-wide sets have 448-512)')
    ap.add_argument('--lr', type=float, default=2e-4)
    ap.add_argument('--warmup', type=int, default=1000)
    ap.add_argument('--val-every', type=int, default=2000)
    ap.add_argument('--save-every', type=int, default=2000)
    ap.add_argument('--log-every', type=int, default=50)
    ap.add_argument('--workers', type=int, default=min(8, os.cpu_count() or 2))
    ap.add_argument('--device', default='cuda' if torch.cuda.is_available() else 'cpu')
    ap.add_argument('--arch', default='full', choices=list(ARCHS), help='full = GuidedSR, lite = GuidedLite (C5)')
    ap.add_argument('--bf', type=int, help='body width (default: full 48, lite 32)')
    ap.add_argument('--nb', type=int, help='body depth (default: full 8, lite 3)')
    ap.add_argument('--corr-ry', type=int, default=15, help='cost-volume reach along y at /4 (0 = none)')
    ap.add_argument('--corr-rx', type=int, help='cost-volume reach along x at /4 (default: full 5, lite 3)')
    ap.add_argument('--match-edges', type=int, default=1, help='match on normalised gradient magnitude (1) or the images (0)')
    ap.add_argument('--sarg', default='raw', choices=['raw', 'neutral'])
    ap.add_argument('--beta0', type=float, default=10.0)
    ap.add_argument('--w-flow', type=float, default=0.2)
    ap.add_argument('--w-flow-still', type=float,
                    help='flow-loss weight on --still-prob batches (default --w-flow): moving an aligned frame costs more')
    ap.add_argument('--w-tex', type=float, default=0.5)
    ap.add_argument('--val-n', type=int, default=0, help='cap the validation crops (tests)')
    ap.add_argument('--init', help='start from these weights (a latest.pth or ema_*.pth): fine-tuning')
    ap.add_argument('--still-prob', type=float, default=0.0,
                    help='share of batches with no or tiny misregistration (the calibrated case)')
    ap.add_argument('--teacher', help='distil from these GuidedSR weights (ema_*.pth, default sizes, --teacher-sarg)')
    ap.add_argument('--teacher-sarg', default='neutral', choices=['raw', 'neutral'])
    ap.add_argument('--w-kd', type=float, default=0.5, help='weight of the L1 to the teacher\'s field')
    ap.add_argument('--curriculum', type=int, default=30000,
                    help='steps over which the misregistration grows from 20 %% to its full range (0 = off)')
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

    FH = a.frame_h
    mk = lambda: make_net(a)
    net = mk().to(dev)
    ema = mk().to(dev).eval()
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
    elif a.init:
        st = torch.load(a.init, map_location=dev)
        w = st['ema'] if isinstance(st, dict) and 'ema' in st else st
        net.load_state_dict(w)
        ema.load_state_dict(w)
        say(f'initialised from {a.init}')
    say(f'params {sum(p.numel() for p in net.parameters()) / 1e3:.0f} k, '
        f'{count_macs(mk()) / 1e9:.2f} GMAC at 160x120, frames {FH}x640, '
        f'device {dev}, amp {amp_dtype}')

    teacher = None
    if a.teacher:              # C5: the lite net learns the full one's look too (masked L1 on the field)
        teacher = GuidedSR(sarg=a.teacher_sarg).to(dev).eval()
        st = torch.load(a.teacher, map_location=dev)
        teacher.load_state_dict(st['ema'] if isinstance(st, dict) and 'ema' in st else st)
        for p in teacher.parameters():
            p.requires_grad_(False)
        say(f'teacher {a.teacher} (w_kd {a.w_kd})')

    data = Frames(a.pairs, FH)
    say('train sets', {k: len(t) for k, t, _ in data.sets})
    vals = val_set(a.pairs, FH)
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
        if torch.rand(()) < 0.5:                 # portrait frames too (the parallax stays along y)
            pair = pair.transpose(2, 3)
        with torch.no_grad():
            still = a.still_prob > 0 and torch.rand(()) < a.still_prob
            bt = make_batch(pair[:, :1], pair[:, 1:], opt=STILL_TRAIN if still else curriculum(it, a.curriculum))
        with torch.autocast(dev.type, dtype=amp_dtype, enabled=amp_dtype is not None):
            field, _, flows = net(bt['lr'], bt['vis'], with_flows=True)
        loss, parts = guided_loss(field.float(), [f.float() for f in flows], bt,
                                  w_flow=a.w_flow_still if still and a.w_flow_still is not None else a.w_flow,
                                  w_tex=a.w_tex)
        if teacher is not None:
            with torch.no_grad(), torch.autocast(dev.type, dtype=amp_dtype, enabled=amp_dtype is not None):
                tf, _ = teacher(bt['lr'], bt['vis'])
            m = F.interpolate(bt['valid'], scale_factor=4.0, mode='nearest')
            l_kd = ((field.float() - tf.float()).abs() * m).sum() / m.sum().clamp_min(1.0)
            loss = loss + a.w_kd * l_kd
            parts['kd'] = float(l_kd.detach())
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
            say('val', json.dumps(validate(ema, vals, dev, it, a.out, amp_dtype)))
    say('DONE', it)


if __name__ == '__main__':
    main()
