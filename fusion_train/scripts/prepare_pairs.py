"""Download the aligned RGB-thermal datasets and pack them for training: both images of a pair grey
uint8 at a common width (640 px: the scale of the app's 4× display, so a crop's content per pixel
is about the same whatever set it came from), one (N, H, W) .npy pair per dataset and split —
memory-mapped by the trainer, so random crops need no decoding.

Per set (C0 survey, PLAN_WIDE_COLORIZE.md):
  * FLIR_aligned — drops the night frames whose visible image sits in a black canvas;
  * LLVIP — video, so every --llvip-step-th frame only;
  * M3FD — a few frames are not 1024×768: everything off the set's main size is dropped;
  * visible → grey with OpenCV's BT.601 weights (the app takes the camera's Y plane).

Splits: CIDIS val and the sets' test splits are kept apart (val / test); the rest is train.
Writes <out>/<set>_<split>_t.npy, …_v.npy and <out>/index.json.

usage: prepare_pairs.py --out /content/pairs [--cache /content/dl] [--sets cidis,flir_aligned,...]
                        [--cidis-dir DIR] [--limit N] [--llvip-step 3] [--workers 8]
"""
import argparse, json, os, sys
from multiprocessing import Pool

import cv2
import numpy as np

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
from guided.sources import SOURCES, read_ref  # noqa: E402

WIDTH = 640


def to_grey8(im):
    if im.ndim == 3:
        im = cv2.cvtColor(im[..., :3], cv2.COLOR_BGR2GRAY) if im.dtype == np.uint8 else im[..., :3].mean(2)
    if im.dtype != np.uint8:                         # 16-bit radiometric: stretch to 8 bits
        lo, hi = np.percentile(im, (0.5, 99.5))
        im = (np.clip((im.astype(np.float32) - lo) / max(hi - lo, 1e-6), 0, 1) * 255 + 0.5).astype(np.uint8)
    return im


def black_canvas(v):
    """FLIR night frames: the RGB image pasted into a black frame (≥ 2 borders almost all black)."""
    h, w = v.shape
    bh, bw = max(1, h // 20), max(1, w // 20)
    strips = (v[:bh], v[-bh:], v[:, :bw], v[:, -bw:])
    return sum(float((s < 6).mean()) > 0.95 for s in strips) >= 2


def load_pair(job):
    tref, vref = job
    try:
        t, v = read_ref(tref), read_ref(vref)
        if t is None or v is None:
            return None, 'unreadable'
        t, v = to_grey8(t), to_grey8(v)
        if t.shape[1] < WIDTH:
            return None, 'small'
        s = WIDTH / t.shape[1]
        size = (WIDTH, int(round(t.shape[0] * s)))
        t = cv2.resize(t, size, interpolation=cv2.INTER_AREA) if s != 1 else t
        v = cv2.resize(v, size, interpolation=cv2.INTER_AREA) if v.shape[::-1] != size else v
        if black_canvas(v):
            return None, 'canvas'
        return (t, v), None
    except Exception as e:                           # a broken file must not stop the pack
        return None, f'{type(e).__name__}'


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', required=True)
    ap.add_argument('--cache', default='/content/dl')
    ap.add_argument('--sets', default=','.join(SOURCES))
    ap.add_argument('--cidis-dir', help='local CIDIS tree (thermal/<split>, visible/<split>)')
    ap.add_argument('--limit', type=int, default=0, help='pairs per set and split (tests)')
    ap.add_argument('--llvip-step', type=int, default=3)
    ap.add_argument('--workers', type=int, default=os.cpu_count() or 2)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    os.makedirs(a.cache, exist_ok=True)
    index = json.load(open(os.path.join(a.out, 'index.json'))) if os.path.exists(os.path.join(a.out, 'index.json')) else {}

    for name in a.sets.split(','):
        fn = SOURCES[name]
        pairs = fn(a.cache, a.cidis_dir) if name == 'cidis' else fn(a.cache)
        for split, items in pairs.items():
            if name == 'llvip':
                items = items[::a.llvip_step]
            if a.limit:
                items = items[:a.limit]
            kind = 'val' if (name == 'cidis' and split == 'val') else ('test' if split in ('test', 'val') else 'train')
            with Pool(a.workers) as pool:
                got = pool.map(load_pair, items, chunksize=8)
            ok = [g for g, _ in got if g is not None]
            why = {}
            for _, r in got:
                if r:
                    why[r] = why.get(r, 0) + 1
            if not ok:
                print(f'{name}/{split}: nothing usable {why}', flush=True)
                continue
            sizes = {}
            for t, _ in ok:
                sizes[t.shape] = sizes.get(t.shape, 0) + 1
            main_size = max(sizes, key=sizes.get)
            keep = [(t, v) for t, v in ok if t.shape == main_size]
            why['off_size'] = len(ok) - len(keep)
            key = f'{name}_{split}'
            for m, arr in (('t', 0), ('v', 1)):
                mm = np.lib.format.open_memmap(os.path.join(a.out, f'{key}_{m}.npy'), mode='w+',
                                               dtype=np.uint8, shape=(len(keep), *main_size))
                for i, p in enumerate(keep):
                    mm[i] = p[arr]
                mm.flush()
                del mm
            index[key] = {'set': name, 'split': split, 'kind': kind, 'n': len(keep),
                          'h': main_size[0], 'w': main_size[1], 'dropped': why}
            json.dump(index, open(os.path.join(a.out, 'index.json'), 'w'), indent=1)
            print(f'{key}: {len(keep)} pairs {main_size[1]}x{main_size[0]} ({kind}) dropped {why}', flush=True)
    print('DONE', flush=True)


if __name__ == '__main__':
    main()
