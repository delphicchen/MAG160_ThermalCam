#!/usr/bin/env python3
"""
v7 on a bare Colab VM (sr_train/PLAN_V7.md): what train_thermal_sr_v6.ipynb sections 1–4 do —
Real-ESRGAN + patched basicsr, FLIR aligned + CIDIS, HR crops — but from the uploaded
/content/v7/sr_train.tgz (this branch's sr_train) instead of a GitHub clone, and the warm
starts and v5 teacher from /content/v7/init/. Run detached; it logs to /content/v7/setup.log,
last line SETUP DONE or SETUP FAILED.
"""
import importlib.util, json, pathlib, shutil, subprocess, sys, tarfile, traceback, urllib.request, zipfile

W = pathlib.Path('/content/v7')
RE = pathlib.Path('/content/Real-ESRGAN')
LOG = W / 'setup.log'


def log(s):
    with open(LOG, 'a') as f:
        f.write(s.rstrip() + '\n')


def sh(cmd, cwd=None):
    r = subprocess.run(cmd, cwd=cwd, shell=isinstance(cmd, str), capture_output=True, text=True)
    log(f'$ {cmd if isinstance(cmd, str) else " ".join(map(str, cmd))}  -> {r.returncode}')
    if r.returncode:
        log(r.stdout[-3000:] + r.stderr[-3000:])
        raise RuntimeError(f'failed: {cmd}')
    return r.stdout


def main():
    if not RE.exists():
        sh(['git', 'clone', '-q', 'https://github.com/xinntao/Real-ESRGAN.git', str(RE)])
    with tarfile.open(W / 'sr_train.tgz') as t:
        t.extractall(RE, filter='data')          # options/ thermal_arch/ scripts/
    sh([sys.executable, '-m', 'pip', 'install', '-q', 'addict', 'yapf', 'lmdb', 'future', 'tqdm', 'tb-nightly'])

    # basicsr 1.4.2: setup.py's exec()/locals() broke on Python 3.13 (PEP 667) — patch the sdist
    if importlib.util.find_spec('basicsr') is None:
        work = pathlib.Path('/tmp/bs'); shutil.rmtree(work, ignore_errors=True); work.mkdir(parents=True)
        meta = json.load(urllib.request.urlopen('https://pypi.org/pypi/basicsr/1.4.2/json'))
        url = next(u['url'] for u in meta['urls'] if u['packagetype'] == 'sdist')
        urllib.request.urlretrieve(url, work / 'b.tgz')
        with tarfile.open(work / 'b.tgz') as t:
            t.extractall(work, filter='data')
        pkg = next(p for p in work.iterdir() if p.is_dir())
        sp = pkg / 'setup.py'
        s = sp.read_text()
        s2 = s.replace("exec(compile(f.read(), version_file, 'exec'))",
                       "_ns = {}\n        exec(compile(f.read(), version_file, 'exec'), _ns)")
        s2 = s2.replace("return locals()['__version__']", "return _ns['__version__']")
        assert s2 != s, 'basicsr setup.py changed'
        sp.write_text(s2)
        sh([sys.executable, '-m', 'pip', 'install', '-q', str(pkg), '--no-deps'])
    pkg_dir = pathlib.Path(importlib.util.find_spec('basicsr').origin).parent
    for f in pkg_dir.rglob('*.py'):              # torchvision ≥ 0.17 moved functional_tensor
        t = f.read_text()
        if 'functional_tensor' in t:
            f.write_text(t.replace('torchvision.transforms.functional_tensor', 'torchvision.transforms.functional'))
    ver = RE / 'realesrgan/version.py'
    if not ver.exists():
        ver.write_text("__version__ = '0.3.0'\n__gitsha__ = 'unknown'\nversion_info = (0, 3, 0)\n")
    p = RE / 'realesrgan/train.py'
    s = p.read_text()
    if 'thermal_v6' not in s:
        s = s.replace("import os.path as osp",
                      "import os.path as osp\nimport sys as _sys\n"
                      "_sys.path.insert(0, osp.dirname(osp.dirname(osp.abspath(__file__))))\n"
                      "import thermal_arch.thermal_degradation  # noqa: F401\n"
                      "import thermal_arch.thermal_v5  # noqa: F401\n"
                      "import thermal_arch.thermal_v6  # noqa: F401", 1)
        p.write_text(s)
    log('install ok')

    # data: FLIR aligned previews (HF mirror) + CIDIS train; CIDIS val stays out (eval)
    from huggingface_hub import hf_hub_download
    raw = pathlib.Path('/content/raw'); (raw / 'flir_aligned').mkdir(parents=True, exist_ok=True)
    if not any((raw / 'flir_aligned').iterdir()):
        zp = hf_hub_download('jsonhash/FLIR_aligned', 'aligned.zip', repo_type='dataset', local_dir='/content/hf')
        with zipfile.ZipFile(zp) as z:
            for n in z.namelist():
                if n.endswith('_PreviewData.jpeg'):
                    with z.open(n) as src, open(raw / 'flir_aligned' / pathlib.Path(n).name, 'wb') as out:
                        shutil.copyfileobj(src, out)
        pathlib.Path(zp).unlink()
    log(f'flir: {len(list((raw / "flir_aligned").iterdir()))}')
    cidis = pathlib.Path('/content/cidis')
    if not (cidis / 'dataset/thermal/train').exists():
        sh(['git', 'clone', '-q', '--depth', '1', '--filter=blob:none', '--sparse',
            'https://github.com/vision-cidis/CIDIS-dataset.git', str(cidis)])
        sh(['git', '-C', str(cidis), 'sparse-checkout', 'set', 'dataset/thermal/train', 'dataset/thermal/val'])
    if not (raw / 'cidis').exists():
        shutil.copytree(cidis / 'dataset/thermal/train', raw / 'cidis')
    log(f'cidis train {len(list((raw / "cidis").iterdir()))}, val {len(list((cidis / "dataset/thermal/val").iterdir()))}')
    meta = RE / 'datasets/meta_info/thermal_hr.txt'
    if not meta.exists():
        sh(f'PYTHONPATH={RE} {sys.executable} scripts/prepare_thermal_dataset.py --raw /content/raw '
           f'--out datasets/thermal_hr --meta datasets/meta_info/thermal_hr.txt --crop 480 --stride 160', cwd=RE)
    log(f'crops: {len(meta.read_text().split())}')

    pm = RE / 'experiments/pretrained_models'; pm.mkdir(parents=True, exist_ok=True)
    for f in (W / 'init').glob('*.pth'):
        shutil.copy(f, pm / f.name)
    sh(f'PYTHONPATH={RE} {sys.executable} -c "import basicsr, thermal_arch.thermal_v6, torch; '
       f'from basicsr.utils.registry import MODEL_REGISTRY as M, ARCH_REGISTRY as A; '
       f'assert \'ThermalBurstModel\' in M._obj_map and \'RepSRVGGBurst\' in A._obj_map; '
       f'print(torch.cuda.get_device_name(0))"', cwd=RE)
    log('SETUP DONE')


if __name__ == '__main__':
    try:
        main()
    except Exception:
        log(traceback.format_exc())
        log('SETUP FAILED')
