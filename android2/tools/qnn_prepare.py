#!/usr/bin/env python3
"""
Snapdragon NPU files for MagViewer (android2/PLAN_NPU_SR.md, stage 2) — into android2/app/qnn/,
which the app build picks up when it is there and which is never committed (.gitignore).

  libs    Qualcomm AI Runtime (QAIRT) device libraries + LiteRT's Qualcomm dispatch library
          → app/qnn/jniLibs/arm64-v8a/, notices → app/qnn/assets/licenses/
  models  the Thermal SR and AI 對齊 LiteRT models compiled ahead of time for each supported SoC
          → app/qnn/assets/npu/qnn/<name>_<SOC>.tflite (needs the litert venv with
          ai-edge-litert-sdk-qualcomm installed: run with that python)

Why the files stay out of git: the QAIRT libraries are under the Qualcomm AI Stack License,
which allows distributing them only in object code inside an application — not standalone,
so not in a public source repository. Anyone building without them gets an app that runs
Thermal SR on ncnn (and on MediaTek NPUs) as before.

The QAIRT version must be the one LiteRT 2.4.1 was built against (its
ai-edge-litert-sdk-qualcomm setup.py: 2.52.0.261104). `libs` reads just the files it needs
out of Qualcomm's 3 GB zip with HTTP range requests (about 70 MB), or out of a local copy
(--zip).

LiteRT's dispatch library goes in under another name (libqc_litert_dispatch.so): LiteRT
picks a vendor's dispatch library by listing a directory for libLiteRtDispatch*.so, and the
app's native library directory already holds MediaTek's. LiteRtSr.kt links it back under its
own name in a directory of the app's for Snapdragon phones.
"""
import argparse, glob, io, os, pathlib, shutil, sys, urllib.request, zipfile

QAIRT = '2.52.0.261104'
QAIRT_URL = ('https://softwarecenter.qualcomm.com/api/download/software/sdks/'
             f'Qualcomm_AI_Runtime_Community/All/{QAIRT}/v{QAIRT}.zip')
LITERT = '2.4.1'
AAR_URL = ('https://dl.google.com/android/maven2/com/google/ai/edge/litert/litert-npu-runtime-qualcomm/'
           f'{LITERT}/litert-npu-runtime-qualcomm-{LITERT}.aar')
DISPATCH_AS = 'libqc_litert_dispatch.so'
# HTP generation per SoC (LiteRT's litert/vendors/qualcomm/supported_soc.csv): Snapdragon
# 8 Gen 2 and later, as far as LiteRT compiles ahead of time for them
SOCS = {'SM8550': 'v73',   # 8 Gen 2
        'SM8650': 'v75',   # 8 Gen 3
        'SM8750': 'v79',   # 8 Elite
        'SM8845': 'v81',   # 8 Gen 5
        'SM8850': 'v81'}   # 8 Elite Gen 5
APP = pathlib.Path(__file__).resolve().parents[1] / 'app'
OUT = APP / 'qnn'
MODELS = [APP / 'src/main/assets/npu/thermal_sr_160x120_fp32.tflite',
          APP / 'src/main/assets/npu/thermal_sr_120x160_fp32.tflite',
          APP / 'src/main/assets/npu/thermal_sr_256x192_fp32.tflite',     # Tiny1B / 1C / 2C (v6)
          APP / 'src/main/assets/npu/thermal_sr_192x256_fp32.tflite',
          APP / 'src/main/assets/npu/align_30x40_fp32.tflite']      # AI 對齊's encoders


class HttpFile(io.RawIOBase):
    """A remote file read with HTTP range requests (zipfile seeks to the members it needs)."""

    def __init__(self, url):
        self.url, self.pos = url, 0
        r = urllib.request.urlopen(urllib.request.Request(url, headers={'Range': 'bytes=0-0'}))
        self.size = int(r.headers['Content-Range'].split('/')[-1])

    def seekable(self): return True
    def readable(self): return True
    def tell(self): return self.pos

    def seek(self, off, whence=0):
        self.pos = off if whence == 0 else (self.pos + off if whence == 1 else self.size + off)
        return self.pos

    def readinto(self, b):
        if self.pos >= self.size or not len(b):
            return 0
        end = min(self.size, self.pos + len(b)) - 1
        req = urllib.request.Request(self.url, headers={'Range': f'bytes={self.pos}-{end}'})
        d = urllib.request.urlopen(req).read()
        b[:len(d)] = d
        self.pos += len(d)
        return len(d)


def libs(a):
    root = f'qairt/{QAIRT}/'
    want = {f'{root}lib/aarch64-android/libQnnHtp.so': None,
            f'{root}lib/aarch64-android/libQnnSystem.so': None,
            f'{root}QNN_NOTICE.txt': 'licenses',
            f'{root}LICENSE.pdf': 'licenses'}
    for v in sorted(set(SOCS.values())):
        want[f'{root}lib/aarch64-android/libQnnHtp{v.upper()}Stub.so'] = None
        want[f'{root}lib/hexagon-{v}/unsigned/libQnnHtp{v.upper()}Skel.so'] = None
    src = open(a.zip, 'rb') if a.zip else io.BufferedReader(HttpFile(QAIRT_URL), buffer_size=1 << 20)
    jni = OUT / 'jniLibs/arm64-v8a'
    lic = OUT / 'assets/licenses'
    shutil.rmtree(jni, ignore_errors=True)
    jni.mkdir(parents=True)
    lic.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(src) as z:
        for name, where in want.items():
            dst = (lic / ('QAIRT_' + name.rsplit('/', 1)[1])) if where else jni / name.rsplit('/', 1)[1]
            dst.write_bytes(z.read(name))
            print(f'{dst.stat().st_size / 2**20:6.1f} MB  {dst.relative_to(APP)}')
    aar = urllib.request.urlopen(AAR_URL).read()
    with zipfile.ZipFile(io.BytesIO(aar)) as z:
        (jni / DISPATCH_AS).write_bytes(z.read('jni/arm64-v8a/libLiteRtDispatch_Qualcomm.so'))
        (lic / 'litert-npu-runtime-qualcomm_LICENSE').write_bytes(z.read('LICENSE'))
        (lic / 'litert-npu-runtime-qualcomm_THIRD_PARTY_NOTICE.txt').write_bytes(z.read('THIRD_PARTY_NOTICE.txt'))
    print(f'{(jni / DISPATCH_AS).stat().st_size / 2**20:6.1f} MB  {(jni / DISPATCH_AS).relative_to(APP)}'
          f'  (libLiteRtDispatch_Qualcomm.so, LiteRT {LITERT})')


def models(a):
    # the QAIRT host libraries link LLVM's libc++.so.1 / libc++abi.so.1 / libunwind.so.1,
    # which plain Linux hosts lack: the Android NDK's host copies will do, linked under the
    # names the SDK asks for (the NDK's libunwind is plain libunwind.so)
    ndk = a.libcxx or next(iter(sorted(glob.glob(os.path.expanduser(
        '~/Android/Sdk/ndk/*/toolchains/llvm/prebuilt/linux-x86_64/lib/x86_64-unknown-linux-gnu')))), '')
    if ndk:
        host = pathlib.Path(a.work) / 'hostlibs'
        host.mkdir(parents=True, exist_ok=True)
        for name, src in (('libc++.so.1', 'libc++.so.1'), ('libc++abi.so.1', 'libc++abi.so.1'),
                          ('libunwind.so.1', 'libunwind.so')):
            (host / name).unlink(missing_ok=True)
            (host / name).symlink_to(pathlib.Path(ndk) / src)
        os.environ['LD_LIBRARY_PATH'] = f'{host}:' + os.environ.get('LD_LIBRARY_PATH', '')
    from ai_edge_litert.aot import aot_compile as aot
    from ai_edge_litert.aot.vendors.qualcomm import target as qualcomm
    out = OUT / 'assets/npu/qnn'
    out.mkdir(parents=True, exist_ok=True)
    tmp = pathlib.Path(a.work)
    for src in map(pathlib.Path, a.model or MODELS):
        for soc in a.soc or SOCS:
            work = tmp / f'{src.stem}_{soc}'
            shutil.rmtree(work, ignore_errors=True)
            res = aot.aot_compile(str(src), output_dir=str(work),
                                  target=qualcomm.Target(soc_model=getattr(qualcomm.SocModel, soc)))
            got = sorted(work.glob('*.tflite'))
            if len(got) != 1 or got[0].stat().st_size == 0:
                sys.exit(f'{src.name} {soc}: compile failed ({res})')
            dst = out / f'{src.stem}_{soc}.tflite'
            shutil.copyfile(got[0], dst)
            print(f'{dst.stat().st_size / 2**20:6.2f} MB  {dst.relative_to(APP)}')


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest='cmd', required=True)
    l = sub.add_parser('libs')
    l.add_argument('--zip', help=f'a local copy of v{QAIRT}.zip (default: read from Qualcomm)')
    m = sub.add_parser('models')
    m.add_argument('--model', action='append', help='a .tflite to compile (default: the app\'s SR, every shape, and the align encoders)')
    m.add_argument('--soc', action='append', choices=list(SOCS), help='default: all of them')
    m.add_argument('--libcxx', help='directory with LLVM libc++.so.1, libc++abi.so.1, libunwind.so (default: the Android NDK\'s host ones)')
    m.add_argument('--work', default=str(pathlib.Path.home() / '.cache/mv_work/qnn/aot'),
                   help='scratch directory (on disk: the compiler writes big temporaries)')
    a = p.parse_args()
    {'libs': libs, 'models': models}[a.cmd](a)
