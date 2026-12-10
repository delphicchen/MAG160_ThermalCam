#!/usr/bin/env python3
"""
Judge the v7 runs on the VM (sr_train/PLAN_V7.md): waits until every run has its last
checkpoint, folds a few checkpoints of each (rep_fold.py --burst) and scores them with
guard_eval.py against v5 and the app's v6 — PSNR (plain + second-order, still + handheld),
heat above the GT, edges on the real .mgt frames — all with and without the range guard.
Run detached; progress in /content/v7/eval_status.log, results in /content/v7/eval/.
"""
import json, os, pathlib, subprocess, sys, time

RE = pathlib.Path('/content/Real-ESRGAN'); W = pathlib.Path('/content/v7')
TAGS = os.environ.get('V7_EVAL_TAGS', 'f96c12,f80c16,f64c24').split(',')
ITERS = [int(i) for i in os.environ.get('V7_EVAL_ITERS', '2500,5000,10000,15000,20000').split(',')]
OUT = W / os.environ.get('V7_EVAL_OUT', 'eval')
ST = W / 'eval_status.log'
env = dict(os.environ, PYTHONPATH=str(RE))


def log(s):
    with open(ST, 'a') as f:
        f.write(time.strftime('%H:%M ') + s + '\n')


ck = lambda t, i: RE / f'experiments/thermal_v7_{t}/models/net_g_{i}.pth'
log('waiting for the last checkpoints')
while not all(ck(t, ITERS[-1]).exists() for t in TAGS):
    time.sleep(60)
time.sleep(60)                                   # let the last save finish
spec = [['v5_full', 'srvgg', str(W / 'init/v5_full_from_ncnn.pth'), 'full'],
        ['v6_full', 'burst', str(W / 'init/v6_full_from_ncnn.pth'), 'full']]
(W / 'folded').mkdir(exist_ok=True)
for t in TAGS:
    for i in ITERS:
        if not ck(t, i).exists():
            continue
        out = W / f'folded/{t}_{i}.pth'
        r = subprocess.run([sys.executable, 'scripts/rep_fold.py', '--burst', '--src', str(ck(t, i)),
                            '--out', str(out)], cwd=RE, env=env, capture_output=True, text=True)
        if r.returncode:
            log(f'fold {t} {i} FAILED {r.stdout[-300:]} {r.stderr[-300:]}')
            continue
        spec.append([f'{t}_{i}', 'burst', str(out), 'full'])
json.dump(spec, open(OUT.with_suffix('.models.json'), 'w'))
log(f'folded, scoring {len(spec)} models')
r = subprocess.run([sys.executable, 'scripts/guard_eval.py', '--models', str(OUT.with_suffix('.models.json')),
                    '--hr', '/content/cidis/dataset/thermal/val', '--real', str(W / 'real_mgt'),
                    '--out', str(OUT), '--status', str(ST)],
                   cwd=RE, env=env, capture_output=True, text=True)
OUT.mkdir(exist_ok=True)
(OUT / 'eval_out.txt').write_text(r.stdout[-20000:] + r.stderr[-5000:])
log('EVAL DONE' if r.returncode == 0 else f'EVAL FAILED rc {r.returncode}')
