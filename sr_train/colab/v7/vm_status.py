# v7 status on the VM, one short exec (sr_train/PLAN_V7.md): per run its newest log line,
# checkpoints, alive or not; then the GPU. Prints only — never blocks.
import os, pathlib, re, subprocess
W = pathlib.Path('/content/v7'); RE = pathlib.Path('/content/Real-ESRGAN')
s = (W / 'setup.log').read_text().splitlines()[-1] if (W / 'setup.log').exists() else 'no setup log'
print('setup:', s)
for log in sorted(W.glob('train_*.log')):
    tag = log.stem[6:]
    pid = (W / f'train_{tag}.pid').read_text().strip() if (W / f'train_{tag}.pid').exists() else ''
    alive = bool(pid) and os.path.exists(f'/proc/{pid}')
    lines = log.read_text(errors='replace').splitlines()
    it = [l for l in lines if 'iter:' in l]
    err = [l for l in lines[-30:] if 'Error' in l or 'Traceback' in l]
    last = it[-1] if it else (lines[-1] if lines else '')
    mi, me, mt = (re.search(r, last) for r in (r'iter:\s*([\d,]+)', r'eta: ([^,\]]+)', r'time \(data\): ([\d.]+)'))
    short = (f'iter {mi.group(1)} {mt.group(1) if mt else "?"} s/it eta {me.group(1) if me else "?"}'
             if mi else last[-160:])
    loss = re.findall(r'(l_\w+): ([\d.e+-]+)', last)
    cks = sorted((RE / f'experiments/thermal_v7_{tag}/models').glob('net_g_*.pth'),
                 key=lambda p: int(re.findall(r'\d+', p.stem)[-1]) if re.findall(r'\d+', p.stem) else -1)
    print(f'{tag}: {"RUN" if alive else "STOP"} | {short} | {" ".join(f"{k} {v}" for k, v in loss)} | '
          f'ckpt {[c.stem[6:] for c in cks][-3:]}' + (f' | ERR {err[-1][-200:]}' if err and not alive else ''))
ev = W / 'eval_status.log'
if ev.exists():
    print('eval:', ev.read_text().splitlines()[-1])
print(subprocess.run(['nvidia-smi', '--query-gpu=utilization.gpu,memory.used,memory.total',
                      '--format=csv,noheader'], capture_output=True, text=True).stdout.strip())
