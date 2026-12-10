"""int8 version of an exported GuidedLite (test6): most convs in int8, the matching part in float.

The calibration table comes from ncnn's own `ncnn2table` (ACIQ, on real network inputs saved
as .npy — e.g. from the app's fusion dumps); then every conv of the groups to keep in float is
dropped from it and `ncnn2int8` quantizes the rest. Groups, found in the graph from the
stage blobs the speed test already uses (assets/guided_bench/models.txt):
  match  everything the softmax over the cost volume depends on (edges, the matching encoder,
         its normalisation, the channel sums) and the 1×1s reading the volume — always float:
         the matching is what goes wrong first, and the fixed sums must stay exact
  f4     the coarse flow head (between the volume and the f4 blob)
  f1     the fine flow head (between the w1 and w2 blobs)
  body / up2 / enc  the field's refinement, its output stage, the encoders
On the 2026-12-08 dump frames (x86 ncnn vs PyTorch, 8-bit levels): body + up2 in int8 (ACIQ)
0.9–1.3 mean, p99 5–9 — test6 ships that (--keep f4,f1,enc); the encoders in int8 move the
flow (1.6–2.9 mean, p99 17–45); KL calibration did worse than ACIQ throughout.

    python fusion_train/scripts/quantize_guided.py --param guided_120x160.param \\
        --bin guided_120x160.bin --tools <ncnn build>/tools/quantize \\
        --lists cal_t.txt,cal_v.txt --shapes [120,160,1],[480,640,1] \\
        --stages "f4=211;w1=225;w2=238;body=253" --keep f4,f1,enc --out S_int8_120x160
"""
import argparse
import os
import subprocess


def read_param(path):
    lines = open(path).read().splitlines()
    layers = []
    for ln in lines[2:]:
        f = ln.split()
        if not f:
            continue
        nb, nt = int(f[2]), int(f[3])
        layers.append({'type': f[0], 'name': f[1], 'bottoms': f[4:4 + nb], 'tops': f[4 + nb:4 + nb + nt],
                       'params': f[4 + nb + nt:]})
    return layers


def ancestors(layers, blob):
    """Layers the blob depends on."""
    prod = {t: L for L in layers for t in L['tops']}
    seen, stack = set(), [blob]
    while stack:
        b = stack.pop()
        L = prod.get(b)
        if L is None or L['name'] in seen:
            continue
        seen.add(L['name'])
        stack.extend(L['bottoms'])
    return seen


def descendants(layers, blob):
    """Layers that depend on the blob."""
    cons = {}
    for L in layers:
        for b in L['bottoms']:
            cons.setdefault(b, []).append(L)
    seen, stack = set(), [blob]
    while stack:
        b = stack.pop()
        for L in cons.get(b, []):
            if L['name'] not in seen:
                seen.add(L['name'])
                stack.extend(L['tops'])
    return seen


def groups(layers, stages):
    convs = {L['name'] for L in layers if L['type'] == 'Convolution'}
    sm = [L for L in layers if L['type'] == 'Softmax']
    assert len(sm) == 1, 'expected one Softmax (the cost volume)'
    vol = sm[0]['bottoms'][0]
    match = ancestors(layers, vol) | {sm[0]['name']}
    # the convs reading the volume (sarg after the softmax, the squeeze cvc): their input comes
    # from the matching part through scalings (BinaryOp) alone
    prod = {t: L for L in layers for t in L['tops']}
    for L in layers:
        if L['type'] != 'Convolution' or L['name'] in match:
            continue
        src = prod.get(L['bottoms'][0])
        if src is None or src['type'] not in ('BinaryOp', 'Softmax'):
            continue                       # (not a Split of an input both parts share)
        while src is not None and src['type'] == 'BinaryOp' and src['name'] not in match:
            src = prod.get(src['bottoms'][0])
        if src is not None and src['name'] in match:
            match.add(L['name'])
    g = {'match': match & convs}
    d_vol = descendants(layers, vol)       # (the volume blob: the f4 head is downstream of it)
    g['f4'] = (ancestors(layers, stages['f4']) & d_vol & convs) - g['match']
    g['f1'] = (descendants(layers, stages['w1']) & ancestors(layers, stages['w2']) & convs) - g['match'] - g['f4']
    g['body'] = descendants(layers, stages['w2']) & ancestors(layers, stages['body']) & convs
    g['up2'] = descendants(layers, stages['body']) & convs
    used = set().union(*g.values())
    g['enc'] = convs - used
    return g


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--param', required=True)
    ap.add_argument('--bin', required=True)
    ap.add_argument('--tools', required=True, help='dir with ncnn2table and ncnn2int8')
    ap.add_argument('--lists', required=True, help='in0 list,in1 list (.npy paths, one per line)')
    ap.add_argument('--shapes', required=True, help='[w,h,c],[w,h,c] of in0, in1')
    ap.add_argument('--stages', required=True, help='f4=blob;w1=blob;w2=blob;body=blob')
    ap.add_argument('--keep', default='', help='groups kept in float besides match: f4,f1,body,up2,enc')
    ap.add_argument('--method', default='aciq', help='ncnn2table calibration: aciq / kl')
    ap.add_argument('--table', help='reuse this calibration table (skips ncnn2table)')
    ap.add_argument('--out', required=True, help='output stem: <out>.param / <out>.bin / <out>.table')
    a = ap.parse_args()
    layers = read_param(a.param)
    stages = dict(kv.split('=') for kv in a.stages.split(';') if kv)
    g = groups(layers, stages)
    for k, v in g.items():
        print(f'{k:5s} {len(v):2d} convs')
    table = a.table or a.out + '.full.table'
    if not a.table:
        subprocess.run([os.path.join(a.tools, 'ncnn2table'), a.param, a.bin, a.lists, table,
                        f'shape={a.shapes}', f'method={a.method}', 'type=1', 'thread=8'], check=True)
    keep = set(g['match']).union(*[g[k] for k in a.keep.split(',') if k])
    kept = []
    for ln in open(table).read().splitlines():
        key = ln.split()[0] if ln.split() else ''
        name = key[:-len('_param_0')] if key.endswith('_param_0') else key
        if name in keep:
            continue
        kept.append(ln)
    open(a.out + '.table', 'w').write('\n'.join(kept) + '\n')
    print(f'int8: {sum(1 for ln in kept if not ln.split()[0].endswith("_param_0"))} convs, '
          f'float: {len(keep)} ({", ".join(["match"] + [k for k in a.keep.split(",") if k])})')
    subprocess.run([os.path.join(a.tools, 'ncnn2int8'), a.param, a.bin, a.out + '.param', a.out + '.bin',
                    a.out + '.table'], check=True)


if __name__ == '__main__':
    main()
