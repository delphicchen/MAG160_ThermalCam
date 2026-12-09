"""Acceptance of an align checkpoint on real phone dumps, with the app's own preprocessing
(alignRender: footprint crop, 4x4 point samples per cell, portrait transposed).

Per burst: shift the visible crop by a known e (fraction of the thermal frame) and check
the prediction moves by -e (slope -1); a net that ignores the visible gives slope 0.
Also the spread of the unshifted prediction across the burst's frames (jitter).

  python scripts/accept_align.py runs/align_v2/corr/align_net.pth <extracted dump dirs...>
"""
import glob, json, sys
import numpy as np, torch

sys.path.insert(0, __import__('os').path.dirname(__import__('os').path.dirname(__import__('os').path.abspath(__file__))))
from guided.align_net import make, margins, v_size


def grid(nw, nh, tr):
    i = (np.arange(4) + 0.5) / 4
    a = (np.arange(nw)[:, None] + i[None]).ravel() / nw          # net x, nw*4
    b = (np.arange(nh)[:, None] + i[None]).ravel() / nh          # net y, nh*4
    A, B = np.meshgrid(a, b)                                       # (nh*4, nw*4)
    return (B, A) if tr else (A, B)                                # upright (fx, fy)


def pool(x, nw, nh):
    return x.reshape(nh, 4, nw, 4).mean((1, 3))


def app_inputs(m, th, up, j, ex=0.0, ey=0.0):
    ow, oh, uw, uh, z = j['thermal_w'], j['thermal_h'], j['visible_w'], j['visible_h'], j['zoom']
    tr = oh > ow
    lo, hi = np.percentile(th, 1), np.percentile(th, 99)
    fx, fy = grid(40, 30, tr)
    t = np.clip((th[np.clip((fy * oh).astype(int), 0, oh - 1), np.clip((fx * ow).astype(int), 0, ow - 1)] - lo)
                / max(hi - lo, 0.01), 0, 1)
    dx, dy = j['dx'] + ex / z, j['dy'] + ey / z
    L, T, W, H = (0.5 + dx - 0.5 / z) * uw, (0.5 + dy - 0.5 / z) * uh, uw / z, uh / z
    # a search net's window reaches past the footprint by its margins (net axes)
    mx, my = margins(m)
    ux, uy = (my, mx) if tr else (mx, my)
    L, T, W, H = L - ux * W, T - uy * H, W * (1 + 2 * ux), H * (1 + 2 * uy)
    vh, vw = v_size(m)
    fx, fy = grid(vw, vh, tr)
    v = up[np.clip((T + fy * H).astype(int), 0, uh - 1), np.clip((L + fx * W).astype(int), 0, uw - 1)] / 255.0
    return pool(t, 40, 30), pool(v, vw, vh), tr


def predict(m, th, up, j, ex=0.0, ey=0.0):
    t, v, tr = app_inputs(m, th, up, j, ex, ey)
    with torch.no_grad():
        q = m(torch.from_numpy(t).float()[None, None], torch.from_numpy(v).float()[None, None])[0, :2].numpy()
    return np.array([q[1], q[0]]) if tr else q                    # upright, thermal-frame fractions


def bursts(dirs):
    seen = {}
    for d in dirs:
        for js in glob.glob(f'{d}/**/fd_*_0.json', recursive=True):
            seen.setdefault(js.split('/')[-1][3:25], js[:-7])
    return [seen[k] for k in sorted(seen)]


def main():
    ck, dirs = sys.argv[1], sys.argv[2:]
    st = torch.load(ck, map_location='cpu')
    m = make(st['arch']).eval(); m.load_state_dict(st['model'])
    es = np.array([-0.2, -0.1, -0.05, 0.0, 0.05, 0.1, 0.2])
    e0 = 3
    print(f'{st["arch"]} it {st["it"]}')
    print(f'{"burst":<22} {"slope x":>8} {"slope y":>8} {"fit err":>8} | {"residual now (thermal px)":>26} {"jitter px":>10}')
    sx_all, sy_all, err_all = [], [], []
    for stem in bursts(dirs):
        frames = sorted(glob.glob(stem + '_*.json'), key=lambda s: int(s[:-5].rsplit('_', 1)[1]))
        base = []
        for f in frames:
            j = json.load(open(f)); s = f[:-5]
            th = np.fromfile(s + '.dn.f32', np.float32).reshape(j['thermal_h'], j['thermal_w'])
            up = np.fromfile(s + '.u8', np.uint8).reshape(j['visible_h'], j['visible_w'])
            base.append(predict(m, th, up, j))
        j = json.load(open(frames[0])); s = frames[0][:-5]
        th = np.fromfile(s + '.dn.f32', np.float32).reshape(j['thermal_h'], j['thermal_w'])
        up = np.fromfile(s + '.u8', np.uint8).reshape(j['visible_h'], j['visible_w'])
        px = np.array([predict(m, th, up, j, e, 0)[0] for e in es])
        py = np.array([predict(m, th, up, j, 0, e)[1] for e in es])
        sx, sy = np.polyfit(es, px, 1)[0], np.polyfit(es, py, 1)[0]
        err = np.sqrt(np.mean(np.r_[px - px[e0] + es, py - py[e0] + es] ** 2))
        b = np.array(base) * (j['thermal_w'], j['thermal_h'])
        print(f'{stem.split("/")[-1][3:25]:<22} {sx:+8.2f} {sy:+8.2f} {err:8.3f} | '
              f'{b[:, 0].mean():+11.1f} ,{b[:, 1].mean():+6.1f}{"":>7} {b.std(0).max():8.2f}')
        sx_all.append(sx); sy_all.append(sy); err_all.append(err)
    print(f'median slope x {np.median(sx_all):+.2f}  y {np.median(sy_all):+.2f}  (want -1)   '
          f'median fit err {np.median(err_all):.3f} (thermal-frame fraction)')


if __name__ == '__main__':
    main()
