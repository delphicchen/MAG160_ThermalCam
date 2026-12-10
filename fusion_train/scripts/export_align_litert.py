"""The AI 對齊 net (SearchAlignNet) for the NPU: its two encoders as one LiteRT model, the
rest stays on the CPU (LiteRtAlign.kt + ncnn_align_net.cpp's nativeMatch).

NPU part: BN folded into the convs, so only CONV_2D / ADD / RELU — what every NPU runs.
  in  t (1, 30, 40, 1)    the thermal crop, already standardised (x − mean) / sqrt(var + 1e-4)
      v (1, 100, 136, 1)  the visible search window, standardised the same way
  out ft (1, 15, 20, C)   thermal features, not normalised
      fv (1, 25, 34, C)   visible features, not normalised
CPU part: L2-normalise every cell, correlate ft with fv at the (2ry+1)(2rx+1) shifts
(mean over the 15×20 cells), × temp, softmax, soft-argmax → [dx, dy, peak] — what
SearchAlignNet.forward does after its encoders. Its constants go to a JSON beside the model.

Checks the whole path (numpy CPU part on the LiteRT CPU interpreter's features) against the
PyTorch model on the align inputs saved in phone fusion dumps (.al_t.f32 / .al_v.f32).

  litert venv: python scripts/export_align_litert.py runs/align_v4/search32d/align_net.pth \
      <dump dirs...> --out ../android2/app/src/main/assets/npu
"""
import argparse, glob, json, os, sys

import numpy as np
import torch
import torch.nn as nn

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from guided.align_net import SearchAlignNet, _Res, make  # noqa: E402

T_H, T_W, V_H, V_W = 30, 40, 100, 136


def fold(conv, bn):
    s = bn.weight / torch.sqrt(bn.running_var + bn.eps)
    c = nn.Conv2d(conv.in_channels, conv.out_channels, conv.kernel_size, conv.stride, conv.padding, bias=True)
    b = conv.bias if conv.bias is not None else torch.zeros(conv.out_channels)
    c.weight.data = conv.weight.data * s[:, None, None, None]
    c.bias.data = (b - bn.running_mean) * s + bn.bias
    return c


def relu_of(act):
    if not isinstance(act, nn.ReLU):
        raise SystemExit(f'activation {type(act).__name__}: only ReLU nets are exported')
    return nn.ReLU()


class Block(nn.Module):
    def __init__(self, m):
        super().__init__()
        if isinstance(m, _Res):
            self.res = True
            cv, conv, bn = m.body
            self.f = nn.Sequential(fold(cv[0], cv[1]), relu_of(cv[2]), fold(conv, bn))
            self.act = relu_of(m.act)
        elif isinstance(m, nn.Sequential):            # _cv: conv, BN, act
            self.res = False
            self.f = nn.Sequential(fold(m[0], m[1]), relu_of(m[2]))
        else:                                         # the last plain conv
            self.res = False
            self.f = m

    def forward(self, x):
        return self.act(x + self.f(x)) if self.res else self.f(x)


class Encoders(nn.Module):
    def __init__(self, net):
        super().__init__()
        self.et = nn.Sequential(*[Block(m) for m in net.enc_t])
        self.ev = nn.Sequential(*[Block(m) for m in net.enc_v])

    def forward(self, t, v):                          # NHWC in and out
        ft = self.et(t.permute(0, 3, 1, 2)).permute(0, 2, 3, 1)
        fv = self.ev(v.permute(0, 3, 1, 2)).permute(0, 2, 3, 1)
        return ft, fv


def std(x):
    d = x - x.mean()
    return (d / np.sqrt((d * d).mean() + 1e-4)).astype(np.float32)


def match(ft, fv, k):
    """The CPU part, as nativeMatch does it: ft (fh, fw, C), fv (fh+2ry, fw+2rx, C)."""
    ft = ft / np.maximum(np.linalg.norm(ft, axis=-1, keepdims=True), 1e-12)
    fv = fv / np.maximum(np.linalg.norm(fv, axis=-1, keepdims=True), 1e-12)
    fh, fw, ry, rx = k['fh'], k['fw'], k['ry'], k['rx']
    s = np.array([(ft * fv[i:i + fh, j:j + fw]).sum(-1).mean()
                  for i in range(2 * ry + 1) for j in range(2 * rx + 1)]) * k['temp']
    p = np.exp(s - s.max()); p /= p.sum()
    dy, dx = np.divmod(np.arange(len(p)), 2 * rx + 1)
    return np.array([(p * (dx - rx)).sum() / fw, (p * (dy - ry)).sum() / fh, p.max()])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('pth')
    ap.add_argument('dumps', nargs='+')
    ap.add_argument('--out', required=True)
    ap.add_argument('--name', default='align_30x40_fp32')
    a = ap.parse_args()

    st = torch.load(a.pth, map_location='cpu')
    net = make(st['arch']).eval()
    net.load_state_dict(st['model'])
    if not isinstance(net, SearchAlignNet) or type(net) is not SearchAlignNet:
        raise SystemExit(f'{st["arch"]}: not a SearchAlignNet')
    if net.v_size != (V_H, V_W):
        raise SystemExit(f'v_size {net.v_size}, the app feeds {(V_H, V_W)}')
    enc = Encoders(net).eval()
    k = dict(fh=net.fh, fw=net.fw, ry=net.ry, rx=net.rx, c=net.enc_t[-1].out_channels,
             temp=float(net.temp), arch=st['arch'], it=st.get('it'))

    data = []
    for d in a.dumps:
        for f in sorted(glob.glob(f'{d}/**/*.al_t.f32', recursive=True)):
            t = np.fromfile(f, np.float32)
            v = np.fromfile(f[:-len('.al_t.f32')] + '.al_v.f32', np.float32)
            if t.size == T_H * T_W and v.size == V_H * V_W:
                data.append((t.reshape(T_H, T_W), v.reshape(V_H, V_W)))
    print(f'{len(data)} dumped align inputs')
    if len(data) < 8:
        raise SystemExit('not enough dumped align inputs')

    # PyTorch: the folded encoders + numpy CPU part against the model itself
    with torch.no_grad():
        ref = [net(torch.from_numpy(t)[None, None], torch.from_numpy(v)[None, None])[0].numpy() for t, v in data]
        sample = tuple(torch.from_numpy(std(x))[None, ..., None] for x in data[0])
        ft, fv = enc(*sample)
        print('folded encoders + CPU part vs PyTorch:', np.abs(match(ft[0].numpy(), fv[0].numpy(), k) - ref[0]).max())

    import litert_torch
    from ai_edge_litert.interpreter import Interpreter
    os.makedirs(a.out, exist_ok=True)
    path = os.path.join(a.out, a.name + '.tflite')
    litert_torch.convert(enc, sample).export(path)
    it = Interpreter(model_path=path)
    sig = it.get_signature_list()
    key = next(iter(sig))
    print('signature', key, sig[key])
    run = it.get_signature_runner(key)
    ins, outs = sig[key]['inputs'], sig[key]['outputs']
    print('ops', sorted({d['op_name'] for d in it._get_ops_details()}))

    # which input / output is which, by shape
    det = {d['name']: d for d in run.get_input_details().values()} if hasattr(run, 'get_input_details') else None
    in_shapes = {n: tuple(run.get_input_details()[n]['shape']) for n in ins}
    t_in = next(n for n in ins if in_shapes[n] == (1, T_H, T_W, 1))
    v_in = next(n for n in ins if in_shapes[n] == (1, V_H, V_W, 1))

    err, conf = [], []
    for (t, v), r in zip(data, ref):
        o = run(**{t_in: std(t)[None, ..., None], v_in: std(v)[None, ..., None]})
        f1, f2 = (o[n][0] for n in outs)
        if f1.shape[0] != k['fh']:
            f1, f2 = f2, f1
        y = match(f1, f2, k)
        err.append(np.abs(y[:2] - r[:2]).max()); conf.append(abs(y[2] - r[2]))
    print(f'LiteRT CPU + CPU part vs PyTorch on {len(data)} inputs: shift max {max(err):.2e}, '
          f'confidence max {max(conf):.2e}')
    out_shapes = {n: list(run.get_output_details()[n]['shape']) for n in outs}
    k.update(t_input=t_in, v_input=v_in,
             ft_output=next(n for n in outs if out_shapes[n][1] == k['fh']),
             fv_output=next(n for n in outs if out_shapes[n][1] == k['fh'] + 2 * k['ry']),
             signature=key)
    json.dump(k, open(os.path.join(a.out, a.name + '.json'), 'w'), indent=1)
    print('wrote', path, os.path.getsize(path), 'bytes;', k)


if __name__ == '__main__':
    main()
