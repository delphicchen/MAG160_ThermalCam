"""Image-ranging controller sim (the app's alignRender loop) + confidence stats, for one
align checkpoint on phone fusion dumps.

Per burst: start from the dump's focus 1/Z, run the closed loop 40 answers (gain by
confidence, probe ladder while nothing matches), report the image distance it settles on.
Confidence: at the dump's registration (real), with another burst's visible (shuffled), and
with a blank / faint-noise visible (blank) — the app's ALIGN_CONF_LO / _HI sit between.

  python scripts/sim_ranging.py [--v1] runs/align_v4/search32d/align_net.pth <dump dirs...>

Default: the 2.16.1 loop — no update below LO 0.2 (a wrong visible scores up to ~0.27),
the cross-line correction c0 + c1·(1/Z) along the line's normal (fitted by NLMS, so a tilted
parallax line no longer runs into a fixed cap close up), decaying while nothing matches; the
run starts from the burst's own distance source (src_invz) when the dump has it.
--v1: 2.16's loop (LO 0.05, a 2-D offset clamped to ±0.05), from the dump's 1/Z.
"""
import json, os, sys
import numpy as np, torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from accept_align import app_inputs, bursts, make  # noqa: E402

V1 = '--v1' in sys.argv
if V1:
    sys.argv.remove('--v1')
G, GO, MAXZ, SCAN, LADDER = 0.3, 0.05, 2.5, 8, [0, .8, 1.6, 2.4]
LO, HI = (0.05, 0.2) if V1 else tuple(float(x) for x in os.environ.get('SIM_LOHI', '0.2,0.45').split(','))
C0_MAX, C1_MAX, DECAY = 0.05, 0.04, 0.989
ACQ = 0.0 if V1 else float(os.environ.get('SIM_ACQ', '0.4'))   # to take a lock; LO keeps it


def main():
    st = torch.load(sys.argv[1], map_location='cpu')
    m = make(st['arch']).eval(); m.load_state_dict(st['model'])

    def net(t, v):
        with torch.no_grad():
            return m(torch.from_numpy(t).float()[None, None], torch.from_numpy(v).float()[None, None])[0].numpy()

    def load(stem):
        f = stem + '_0.json'; j = json.load(open(f)); s = f[:-5]
        th = np.fromfile(s + '.dn.f32', np.float32).reshape(j['thermal_h'], j['thermal_w'])
        up = np.fromfile(s + '.u8', np.uint8).reshape(j['visible_h'], j['visible_w'])
        return th, up, j

    def sim(th, up, j, seed, n=40):
        cal = j['calib']; pts = {}
        for c in cal: pts.setdefault(c['invZ'], []).append((c['dx'], c['dy']))
        iz = np.array(sorted(pts)); D = np.array([np.mean(pts[k], 0) for k in iz])
        kx = np.polyfit([c['invZ'] for c in cal], [c['dx'] for c in cal], 1)[0]
        ky = np.polyfit([c['invZ'] for c in cal], [c['dy'] for c in cal], 1)[0]

        def reg(u):
            if u <= iz[0]: return D[0] + np.array([kx, ky]) * (u - iz[0])
            if u >= iz[-1]: return D[-1] + np.array([kx, ky]) * (u - iz[-1])
            i = np.searchsorted(iz, u) - 1; t = (u - iz[i]) / (iz[i + 1] - iz[i]); return D[i] + (D[i + 1] - D[i]) * t
        z, tr = j['zoom'], j['thermal_h'] > j['thermal_w']; kk = kx * kx + ky * ky
        img, off, low, probe, hist, lock = None, np.zeros(2), 0, None, [], False
        nrm = np.array([-ky, kx]) / np.sqrt(kk); c0 = c1 = 0.0
        cross = lambda u: off if V1 else nrm * (c0 + c1 * u)
        for _ in range(n):
            u = min(max(probe if probe is not None else (img if img is not None else seed), 0), MAXZ)
            r = reg(u) + cross(u); t, v, _ = app_inputs(m, th, up, dict(j, dx=r[0], dy=r[1])); q = net(t, v)
            p = (np.array([q[1], q[0]]) if tr else q[:2]) / z; c = q[2]
            if c < (LO if lock else max(LO, ACQ)):
                low += 1
                if low >= SCAN: lock = False
                if low % SCAN == 0: probe = LADDER[(low // SCAN - 1) % len(LADDER)]
                if not V1: c0 *= DECAY; c1 *= DECAY
                hist.append(('lo', u, c)); continue
            low, probe, lock = 0, None, True
            g = G * min(max((c - LO) / (HI - LO), 0), 1); du = (p @ [kx, ky]) / kk
            img = min(max(u + g * du, 0), MAXZ)
            if V1:
                off = np.clip(off + g / G * GO * (p - np.array([kx, ky]) * du), -.05, .05)
            else:
                e = p @ nrm; go = g / G * GO; w = 1 + u * u        # NLMS on [1, u]
                c0 = float(np.clip(c0 + go * e / w, -C0_MAX, C0_MAX))
                c1 = float(np.clip(c1 + go * e * u / w, -C1_MAX, C1_MAX))
            hist.append(('ok', img, c))
        return img, hist

    stems = bursts(sys.argv[2:]); data = [load(s) for s in stems]
    print(st['arch'], 'it', st['it'])
    for stem, (th, up, j) in zip(stems, data):
        s0 = j['invZ'] if V1 or 'align' not in j else j['align'].get('src_invz', j['invZ'])
        img, h = sim(th, up, j, s0 if np.isfinite(s0) else 0, 60)
        first = next((i for i, x in enumerate(h) if x[0] == 'ok'), None); tail = [x[1] for x in h[-10:] if x[0] == 'ok']
        print(f'{stem.split("/")[-1][3:22]:<20} start {1 / max(s0, 1e-3):6.2f} m → image '
              f'{("%.2f m" % (1 / max(img, 1e-3))) if img is not None else "none":>8}  first ok {first}, '
              f'spread ±{(np.std([1 / max(x, 1e-3) for x in tail]) if tail else 0):.3f} m, conf {np.mean([x[2] for x in h[-10:]]):.2f}')
    rng = np.random.default_rng(0); real, shuf, blank = [], [], []
    for k, (th, up, j) in enumerate(data):
        t, v, _ = app_inputs(m, th, up, j); real.append(net(t, v)[2])
        th2, up2, j2 = data[(k + 1 + rng.integers(len(data) - 1)) % len(data)]
        shuf.append(net(t, app_inputs(m, th2, up2, j2)[1])[2])
        blank.append(net(t, np.full_like(v, v.mean()))[2])
        blank.append(net(t, np.clip(v.mean() + .02 * rng.standard_normal(v.shape), 0, 1))[2])
    for k, x in (('real', real), ('shuffled', shuf), ('blank', blank)):
        print(f'conf {k:9s} median {np.median(x):.3f}  p10 {np.percentile(x, 10):.3f}  '
              f'p90 {np.percentile(x, 90):.3f}  max {np.max(x):.3f}')


if __name__ == '__main__':
    main()
