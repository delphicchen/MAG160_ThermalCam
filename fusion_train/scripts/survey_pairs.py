"""C0 data survey (runs on a Colab VM, detached): download the RGB-thermal pair datasets, pair the
files, and judge each set for guided thermal SR — pair counts, image sizes, whether the visible
frame really is aligned with the thermal one, how dark the visible frames are — plus contact
sheets to look at by eye. Results land in /content/c0 (log.txt, summary.json, sheets/, readme/).

Alignment check: gradient-magnitude maps of both images (visible resized to the thermal grid),
phase correlation → the residual global shift, and the same in four quadrants → their spread
(a scale / rotation / parallax mismatch shows up there even when the global shift is 0).

usage (on the VM): python survey_pairs.py [dataset ...]   default: all
"""
import json, os, random, re, subprocess, sys, time, traceback, zipfile
import cv2
import numpy as np

OUT = '/content/c0'
N_ALIGN = 120          # pairs per dataset for the alignment numbers
N_SHEET = 20           # pairs per dataset on the contact sheets
TILE_W = 320
for d in ('sheets', 'readme'):
    os.makedirs(f'{OUT}/{d}', exist_ok=True)
LOG = open(f'{OUT}/log.txt', 'a', buffering=1)


def log(*a):
    print(time.strftime('%H:%M:%S'), *a, file=LOG)


def run(cmd, **kw):
    log('$', ' '.join(cmd))
    subprocess.run(cmd, check=True, stdout=LOG, stderr=LOG, **kw)


def hf(repo, fn):
    from huggingface_hub import hf_hub_download
    t = time.time()
    p = hf_hub_download(repo, fn, repo_type='dataset', local_dir='/content/hf/' + repo.replace('/', '_'))
    log(f'got {repo}/{fn} {os.path.getsize(p) / 1e6:.0f} MB in {time.time() - t:.0f}s')
    return p


def hf_readmes(repo, name):
    from huggingface_hub import hf_hub_download
    for fn in ('README.md', 'README_en.md'):
        try:
            p = hf_hub_download(repo, fn, repo_type='dataset', local_dir='/content/hf_readme/' + name)
            os.replace(p, f'{OUT}/readme/{name}_{fn}')
        except Exception as e:                      # not every mirror has both
            log(f'no {fn} in {repo}: {type(e).__name__}')


def decode(buf):
    return cv2.imdecode(np.frombuffer(buf, np.uint8), cv2.IMREAD_UNCHANGED)


# ---- sources: each returns {split: [(thermal_ref, visible_ref), ...]} and a reader -------------

def src_flir():
    z = zipfile.ZipFile(hf('jsonhash/FLIR_aligned', 'aligned.zip'))
    hf_readmes('jsonhash/FLIR_aligned', 'flir_aligned')
    names = set(z.namelist())
    split_of = {}
    for split, fn in (('train', 'align/align_train.txt'), ('val', 'align/align_validation.txt')):
        if fn in names:
            for line in z.read(fn).decode().split():
                split_of[line.strip().replace('_PreviewData', '')] = split
    pairs = {}
    for n in sorted(names):
        m = re.fullmatch(r'align/JPEGImages/(FLIR_\d+)_PreviewData\.jpeg', n)
        if m and f'align/JPEGImages/{m[1]}_RGB.jpg' in names:
            pairs.setdefault(split_of.get(m[1], 'unsplit'), []).append(
                (n, f'align/JPEGImages/{m[1]}_RGB.jpg'))
    return pairs, lambda r: decode(z.read(r))


def src_llvip():
    z = zipfile.ZipFile(hf('jsonhash/LLVIP', 'LLVIP.zip'))
    hf_readmes('jsonhash/LLVIP', 'llvip')
    names = set(z.namelist())
    if 'LLVIP/README.md' in names:
        open(f'{OUT}/readme/llvip_zip_README.md', 'wb').write(z.read('LLVIP/README.md'))
    pairs = {}
    for n in sorted(names):
        m = re.fullmatch(r'LLVIP/infrared/(train|test)/(\d+)\.jpg', n)
        if m and f'LLVIP/visible/{m[1]}/{m[2]}.jpg' in names:
            pairs.setdefault(m[1], []).append((n, f'LLVIP/visible/{m[1]}/{m[2]}.jpg'))
    return pairs, lambda r: decode(z.read(r))


def src_m3fd():
    z = zipfile.ZipFile(hf('junyinz/M3FD', 'M3FD.zip'))
    names = set(z.namelist())
    root = next(n.split('/')[0] for n in names if '/trainA/' in n)

    def grey_share(folder):                         # thermal frames are stored as R=G=B
        ns = sorted(n for n in names if f'/{folder}/' in n and n.endswith('.png'))[:12]
        g = 0
        for n in ns:
            im = decode(z.read(n))
            g += im.ndim == 2 or (np.abs(im[..., 0].astype(int) - im[..., 2]).mean() < 1.0)
        return g / max(len(ns), 1)
    a, b = grey_share('trainA'), grey_share('trainB')
    ir, vi = ('A', 'B') if a >= b else ('B', 'A')
    log(f'm3fd: grey share trainA {a:.2f} trainB {b:.2f} → infrared = {ir}')
    pairs = {}
    for split in ('train', 'test'):
        for n in sorted(names):
            m = re.fullmatch(rf'{re.escape(root)}/{split}{ir}/([^/]+\.png)', n)
            if m and f'{root}/{split}{vi}/{m[1]}' in names:
                pairs.setdefault(split, []).append((n, f'{root}/{split}{vi}/{m[1]}'))
    return pairs, lambda r: decode(z.read(r))


def src_cidis():
    d = '/content/cidis'
    if not os.path.isdir(d):
        run(['git', 'clone', '-q', '--depth', '1', '--filter=blob:none', '--sparse',
             'https://github.com/vision-cidis/CIDIS-dataset.git', d])
        run(['git', '-C', d, 'sparse-checkout', 'set', 'dataset/thermal', 'dataset/visible'])
    if os.path.exists(f'{d}/README.md'):
        open(f'{OUT}/readme/cidis_README.md', 'wb').write(open(f'{d}/README.md', 'rb').read())
    pairs = {}
    for split in ('train', 'val', 'test'):
        td = f'{d}/dataset/thermal/{split}'
        if not os.path.isdir(td):
            continue
        for fn in sorted(os.listdir(td)):
            v = f'{d}/dataset/visible/{split}/' + fn.replace('_th.', '_vis.')
            if os.path.exists(v):
                pairs.setdefault(split, []).append((f'{td}/{fn}', v))
    return pairs, lambda r: cv2.imread(r, cv2.IMREAD_UNCHANGED)


def src_msrs():
    d = '/content/MSRS'
    if not os.path.isdir(d):
        run(['git', 'clone', '-q', '--depth', '1', 'https://github.com/Linfeng-Tang/MSRS.git', d])
    open(f'{OUT}/readme/msrs_README.md', 'wb').write(open(f'{d}/README.md', 'rb').read())
    pairs = {}
    for split in ('train', 'test'):
        td = f'{d}/{split}/ir'
        if not os.path.isdir(td):
            continue
        for fn in sorted(os.listdir(td)):
            v = f'{d}/{split}/vi/{fn}'
            if os.path.exists(v):
                pairs.setdefault(split, []).append((f'{td}/{fn}', v))
    return pairs, lambda r: cv2.imread(r, cv2.IMREAD_UNCHANGED)


SOURCES = {'cidis': src_cidis, 'msrs': src_msrs, 'flir_aligned': src_flir,
           'llvip': src_llvip, 'm3fd': src_m3fd}


# ---- measurements -------------------------------------------------------------------------------

def grey(im):
    """(float32 grey, stored-as-grey flag); 16-bit and colour inputs both handled."""
    if im.ndim == 3:
        im = im[..., :3]
        g_flag = bool(np.abs(im[..., 0].astype(np.int32) - im[..., 2]).mean() < 1.0)
        im = cv2.cvtColor(im, cv2.COLOR_BGR2GRAY) if im.dtype == np.uint8 else im.mean(axis=2)
    else:
        g_flag = True
    return im.astype(np.float32), g_flag


def stretch(g):
    lo, hi = np.percentile(g, (1, 99))
    return np.clip((g - lo) / max(hi - lo, 1e-6), 0, 1).astype(np.float32)


def grad_map(g):
    g = cv2.GaussianBlur(stretch(g), (0, 0), 1.5)
    m = cv2.magnitude(cv2.Sobel(g, cv2.CV_32F, 1, 0, ksize=3), cv2.Sobel(g, cv2.CV_32F, 0, 1, ksize=3))
    return m / (m.mean() + 1e-6)


def phase_shift(a, b):
    win = cv2.createHanningWindow((a.shape[1], a.shape[0]), cv2.CV_32F)
    (dx, dy), resp = cv2.phaseCorrelate(a, b, win)
    return dx, dy, resp


def align(t, v):
    """Shift of the visible grad map against the thermal one (thermal pixels), global + 2×2."""
    gt, gv = grad_map(t), grad_map(cv2.resize(v, (t.shape[1], t.shape[0]), interpolation=cv2.INTER_AREA))
    dx, dy, r = phase_shift(gt, gv)
    h, w = gt.shape
    qs = []
    for y0 in (0, h // 2 - h // 8):
        for x0 in (0, w // 2 - w // 8):
            sl = (slice(y0, y0 + h // 2 + h // 8), slice(x0, x0 + w // 2 + w // 8))
            qs.append(phase_shift(gt[sl].copy(), gv[sl].copy()))
    qx, qy = [q[0] for q in qs], [q[1] for q in qs]
    return {'dx': dx, 'dy': dy, 'resp': r,
            'spread': float(max(np.ptp(qx), np.ptp(qy))), 'q_resp': float(np.median([q[2] for q in qs]))}


def tile_row(t, v, name):
    """visible | thermal | thermal + visible edges (cyan) — misalignment is obvious in the third."""
    th, tw = t.shape
    vt = cv2.resize(v, (tw, th), interpolation=cv2.INTER_AREA)
    tc = cv2.applyColorMap((stretch(t) * 255).astype(np.uint8), cv2.COLORMAP_INFERNO)
    vg = cv2.cvtColor((stretch(vt) * 255).astype(np.uint8), cv2.COLOR_GRAY2BGR)
    ed = cv2.Canny((stretch(vt) * 255).astype(np.uint8), 60, 160)
    ov = tc.copy()
    ov[ed > 0] = (255, 255, 0)
    s = TILE_W / tw
    row = np.hstack([cv2.resize(x, (TILE_W, int(th * s))) for x in (vg, tc, ov)])
    cv2.putText(row, name, (6, 18), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (0, 255, 0), 1, cv2.LINE_AA)
    return row


def survey(name):
    t0 = time.time()
    pairs, read = SOURCES[name]()
    counts = {k: len(v) for k, v in pairs.items()}
    log(f'{name}: pairs {counts}')
    allp = [p for v in pairs.values() for p in v]
    rng = random.Random(0)
    sample = rng.sample(allp, min(N_ALIGN, len(allp)))
    t_sizes, v_sizes, t_grey, v_grey, dark, al = {}, {}, 0, 0, 0, []
    rows = []
    for i, (tr, vr) in enumerate(sample):
        try:
            ti, vi = read(tr), read(vr)
            t, tg = grey(ti)
            v, vg = grey(vi)
        except Exception as e:
            log(f'{name}: unreadable {tr}: {e}')
            continue
        t_sizes[f'{t.shape[1]}x{t.shape[0]}'] = t_sizes.get(f'{t.shape[1]}x{t.shape[0]}', 0) + 1
        v_sizes[f'{v.shape[1]}x{v.shape[0]}'] = v_sizes.get(f'{v.shape[1]}x{v.shape[0]}', 0) + 1
        t_grey += tg
        v_grey += vg
        vmean = float(v.mean() / (255.0 if vi.dtype == np.uint8 else max(v.max(), 1)))
        dark += vmean < 0.15
        a = align(t, v)
        a['pair'] = os.path.basename(tr)
        al.append(a)
        if i < N_SHEET:
            rows.append(tile_row(t, v, f'{a["pair"]}  d=({a["dx"]:+.1f},{a["dy"]:+.1f}) sp={a["spread"]:.1f}'))
    n = len(al)
    mag = np.array([np.hypot(a['dx'], a['dy']) for a in al])
    good = np.array([a['resp'] for a in al]) >= 0.05          # phase peak worth trusting
    res = {
        'pairs': counts, 'total': sum(counts.values()), 'sampled': n,
        'thermal_sizes': t_sizes, 'visible_sizes': v_sizes,
        'thermal_stored_grey': t_grey / max(n, 1), 'visible_stored_grey': v_grey / max(n, 1),
        'visible_dark_share': dark / max(n, 1),
        'shift_px_median': float(np.median(mag)) if n else None,
        'shift_px_p90': float(np.percentile(mag, 90)) if n else None,
        'share_shift_over_2px': float((mag > 2).mean()) if n else None,
        'trusted_share': float(good.mean()) if n else None,
        'shift_px_median_trusted': float(np.median(mag[good])) if good.any() else None,
        'quadrant_spread_median': float(np.median([a['spread'] for a in al])) if n else None,
        'seconds': round(time.time() - t0),
    }
    for k in range(0, len(rows), 10):
        sheet = rows[k:k + 10]
        wmax = max(r.shape[1] for r in sheet)
        sheet = np.vstack([np.pad(r, ((0, 4), (0, wmax - r.shape[1]), (0, 0))) for r in sheet])
        cv2.imwrite(f'{OUT}/sheets/{name}_{k // 10}.jpg', sheet, [cv2.IMWRITE_JPEG_QUALITY, 82])
    json.dump(al, open(f'{OUT}/align_{name}.json', 'w'), indent=1)
    log(f'{name}: done {json.dumps(res)}')
    return res


if __name__ == '__main__':
    todo = sys.argv[1:] or list(SOURCES)
    summary = json.load(open(f'{OUT}/summary.json')) if os.path.exists(f'{OUT}/summary.json') else {}
    for name in todo:
        try:
            summary[name] = survey(name)
        except Exception:
            log(f'{name}: FAILED\n' + traceback.format_exc())
            summary[name] = {'error': traceback.format_exc(limit=3)}
        json.dump(summary, open(f'{OUT}/summary.json', 'w'), indent=1)
    log('ALL DONE')
