"""The aligned RGB-thermal pair datasets (C0 survey, PLAN_WIDE_COLORIZE.md): where to get them and
how their files pair up. Every source returns {split: [(thermal_ref, visible_ref), ...]}; a ref is
('zip', zip_path, member) or ('file', path), read with `read_ref` (zips are opened once per process,
so refs can be handed to a multiprocessing pool).

All of them download without an account: Hugging Face mirrors for FLIR_aligned, LLVIP and M3FD,
GitHub for CIDIS and MSRS.
"""
import os, re, subprocess, zipfile

import cv2
import numpy as np

_ZIPS = {}


def read_ref(ref):
    """Decode one image (any depth, any channel count) from a ref."""
    if ref[0] == 'zip':
        z = _ZIPS.get(ref[1])
        if z is None:
            z = _ZIPS[ref[1]] = zipfile.ZipFile(ref[1])
        return cv2.imdecode(np.frombuffer(z.read(ref[2]), np.uint8), cv2.IMREAD_UNCHANGED)
    return cv2.imread(ref[1], cv2.IMREAD_UNCHANGED)


def _hf(repo, fn, cache):
    from huggingface_hub import hf_hub_download
    return hf_hub_download(repo, fn, repo_type='dataset', local_dir=os.path.join(cache, repo.replace('/', '_')))


def _git(url, dst, sparse=None):
    if os.path.isdir(dst):
        return
    if sparse:
        subprocess.run(['git', 'clone', '-q', '--depth', '1', '--filter=blob:none', '--sparse', url, dst], check=True)
        subprocess.run(['git', '-C', dst, 'sparse-checkout', 'set', *sparse], check=True)
    else:
        subprocess.run(['git', 'clone', '-q', '--depth', '1', url, dst], check=True)


def flir_aligned(cache):
    zp = _hf('jsonhash/FLIR_aligned', 'aligned.zip', cache)
    z = zipfile.ZipFile(zp)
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
            pairs.setdefault(split_of.get(m[1], 'train'), []).append(
                (('zip', zp, n), ('zip', zp, f'align/JPEGImages/{m[1]}_RGB.jpg')))
    return pairs


def llvip(cache):
    zp = _hf('jsonhash/LLVIP', 'LLVIP.zip', cache)
    names = set(zipfile.ZipFile(zp).namelist())
    pairs = {}
    for n in sorted(names):
        m = re.fullmatch(r'LLVIP/infrared/(train|test)/(\d+)\.jpg', n)
        if m and f'LLVIP/visible/{m[1]}/{m[2]}.jpg' in names:
            pairs.setdefault(m[1], []).append((('zip', zp, n), ('zip', zp, f'LLVIP/visible/{m[1]}/{m[2]}.jpg')))
    return pairs


def m3fd(cache):
    """trainA/testA = visible, trainB/testB = infrared (C0: B is stored grey, A is colour)."""
    zp = _hf('junyinz/M3FD', 'M3FD.zip', cache)
    names = set(zipfile.ZipFile(zp).namelist())
    root = next(n.split('/')[0] for n in names if '/trainA/' in n)
    pairs = {}
    for split in ('train', 'test'):
        for n in sorted(names):
            m = re.fullmatch(rf'{re.escape(root)}/{split}B/([^/]+\.png)', n)
            if m and f'{root}/{split}A/{m[1]}' in names:
                pairs.setdefault(split, []).append((('zip', zp, n), ('zip', zp, f'{root}/{split}A/{m[1]}')))
    return pairs


def cidis(cache, local_dir=None):
    """`local_dir`: an existing tree with thermal/<split>/*_th.bmp and visible/<split>/*_vis.bmp
    (a handful of pairs for local tests) instead of the GitHub checkout."""
    if local_dir:
        root = local_dir
    else:
        d = os.path.join(cache, 'cidis')
        _git('https://github.com/vision-cidis/CIDIS-dataset.git', d, ['dataset/thermal', 'dataset/visible'])
        root = os.path.join(d, 'dataset')
    pairs = {}
    for split in ('train', 'val', 'test'):
        td = os.path.join(root, 'thermal', split)
        if not os.path.isdir(td):
            continue
        for fn in sorted(os.listdir(td)):
            v = os.path.join(root, 'visible', split, fn.replace('_th.', '_vis.'))
            if os.path.exists(v):
                pairs.setdefault(split, []).append((('file', os.path.join(td, fn)), ('file', v)))
    return pairs


def msrs(cache):
    d = os.path.join(cache, 'MSRS')
    _git('https://github.com/Linfeng-Tang/MSRS.git', d)
    pairs = {}
    for split in ('train', 'test'):
        td = os.path.join(d, split, 'ir')
        if not os.path.isdir(td):
            continue
        for fn in sorted(os.listdir(td)):
            v = os.path.join(d, split, 'vi', fn)
            if os.path.exists(v):
                pairs.setdefault(split, []).append((('file', os.path.join(td, fn)), ('file', v)))
    return pairs


SOURCES = {'cidis': cidis, 'msrs': msrs, 'flir_aligned': flir_aligned, 'llvip': llvip, 'm3fd': m3fd}
