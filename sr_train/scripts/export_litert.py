#!/usr/bin/env python3
"""
The shipped Thermal SR model (the app's ncnn .param/.bin) → LiteRT .tflite files for the
NPU probe (android2/PLAN_NPU_SR.md, stage 0).

Rebuilt from the ncnn files themselves (same parser as ncnn_to_pth.py), so the .tflite is
exactly what ships: SRVGGNetCompact, convs + PReLU, pixel shuffle ×4, plus the current frame
(channel 0) upsampled nearest. Not clamped: the [0, 1] clamp lowers to RELU_0_TO_1, which
MediaTek's NPU compiler does not take (test13: every model failed to compile with CPU
fallback off), and the app clamps anyway, with the range guard, after the network. The NPU
wants static shapes and channels-last: input 1×H×W×F (F frames, newest first), output
1×4H×4W×1 — one model per frame shape, portrait and landscape.

Sizes are W×H, the app's convention (thermal_160x120 is the landscape MAG160 frame). Writes,
for each --size:
    thermal_sr_<W>x<H>_fp32.tflite    (an NPU may still run it in fp16)
and for each --quant size also
    thermal_sr_<W>x<H>_a8w8.tflite    static int8, calibrated on real MAG160 frames
    thermal_sr_<W>x<H>_a16w8.tflite   int16 activations, int8 weights
    thermal_sr_<W>x<H>.json           each model's I/O type and quantization (scale, zero
                                      point): the quantized ones take and give integers
and checks each on the LiteRT CPU interpreter against the PyTorch rebuild (real frames held
out of the calibration), in 8-bit levels.

--pth takes a plain SRVGGBurst checkpoint instead (v7, sr_train/PLAN_V7.md; any width / depth).
--tile-weights fills every weight from one repeated random block: the speed is the model's,
the picture meaningless, and the file packs to almost nothing — for timing a size on the
phone before it is trained (the app's AI speed test). --prefix names the files.

--resize-real: for a sensor with no dumps of its own (a Tiny's 256×192), the MAG160 frames
are resized to the size — only to check the conversion, so fp32 sizes only. --model-name
goes into the .json as "model" (the app shows it: v6 / v7).

Run in a venv with litert-torch, ai-edge-litert and ai-edge-quantizer (not the training env):

    python sr_train/scripts/export_litert.py \\
        --param android2/app/src/main/assets/model/thermal_160x120_fp16.param \\
        --bin   android2/app/src/main/assets/model/thermal_160x120_fp16.bin \\
        --calib <fusion dump dirs...> --out <dir>
"""

import argparse
import glob
import json
import os
import sys

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ncnn_to_pth import FP16_TAG, layers  # noqa: E402


def read_pth(path):
    """[(weight, bias)] per conv and [slope] per PReLU from a plain SRVGG checkpoint."""
    ck = torch.load(path, map_location='cpu')
    sd = ck.get('params_ema') or ck.get('params') or ck
    n = len([k for k in sd if k.endswith('.weight') and sd[k].dim() == 4])
    convs = [(sd[f'body.{2 * k}.weight'].float().numpy(), sd[f'body.{2 * k}.bias'].float().numpy())
             for k in range(n)]
    slopes = [sd[f'body.{2 * k + 1}.weight'].float().numpy() for k in range(n - 1)]
    return convs, slopes


def tile(convs, slopes, seed=0):
    """Same shapes, values from one repeated block of 4096 (see --tile-weights)."""
    blk = np.random.default_rng(seed).normal(0, 0.02, 4096).astype(np.float32)
    # each layer its own phase of the block: no two weight tensors identical (the converter
    # would share them, and the NPU might keep a shared one cached — faster than real)
    t = lambda a, k: np.resize(np.roll(blk, 97 * k + 1), a.size).reshape(a.shape).astype(np.float32)
    return [(t(w, k), t(b, k)) for k, (w, b) in enumerate(convs)], [np.full_like(a, 0.1) for a in slopes]


def read_ncnn(param, bin_path):
    """[(weight, bias)] per Convolution and [slope] per PReLU, in graph order."""
    buf = open(bin_path, 'rb').read()
    pos = 0
    convs, slopes = [], []

    def f32(n):
        nonlocal pos
        v = np.frombuffer(buf, '<f4', n, pos).copy()
        pos += 4 * n
        return v

    for kind, kv in layers(param):
        if kind == 'Convolution':
            out_ch, k, size = int(kv['0']), int(kv['1']), int(kv['6'])
            tag = int.from_bytes(buf[pos:pos + 4], 'little')
            pos += 4
            if tag == FP16_TAG:
                w = np.frombuffer(buf, '<f2', size, pos).astype(np.float32)
                pos += (2 * size + 3) // 4 * 4
            elif tag == 0:
                w = f32(size)
            else:
                raise SystemExit(f'unsupported weight tag {tag:#x}')
            b = f32(out_ch) if kv.get('5', '0') == '1' else np.zeros(out_ch, np.float32)
            convs.append((w.reshape(out_ch, size // (out_ch * k * k), k, k), b))
        elif kind == 'PReLU':
            slopes.append(f32(int(kv['0'])))
    if pos != len(buf):
        raise SystemExit(f'{bin_path}: read {pos} of {len(buf)} bytes — not this graph')
    return convs, slopes


class ThermalSR(nn.Module):
    """The ncnn graph, channels-last at both ends."""

    def __init__(self, convs, slopes, scale=4):
        super().__init__()
        self.scale = scale
        self.convs = nn.ModuleList()
        for w, b in convs:
            c = nn.Conv2d(w.shape[1], w.shape[0], w.shape[2], padding=w.shape[2] // 2)
            c.weight.data = torch.from_numpy(w)
            c.bias.data = torch.from_numpy(b)
            self.convs.append(c)
        self.acts = nn.ModuleList()
        for s in slopes:
            a = nn.PReLU(len(s))
            a.weight.data = torch.from_numpy(s)
            self.acts.append(a)
        assert len(self.acts) == len(self.convs) - 1

    @property
    def frames(self):
        return self.convs[0].in_channels

    def forward(self, x):                       # (1, H, W, F)
        x = x.permute(0, 3, 1, 2)
        y = x
        for i, c in enumerate(self.convs):
            y = c(y)
            if i < len(self.acts):
                y = self.acts[i](y)
        y = F.pixel_shuffle(y, self.scale)
        y = y + F.interpolate(x[:, :1], scale_factor=self.scale, mode='nearest')
        return y.permute(0, 2, 3, 1)            # (1, 4H, 4W, 1), not clamped (see the top)


def real_inputs(dirs, h, w, nf, resize=False):
    """Real MAG160 fields from fusion dumps as the app feeds SR: each burst frame with the
    ones before it (oldest repeated), 0..1 over the current frame's 1–99 % range, turned
    to h × w (a frame of the other orientation transposed; with [resize], also scaled)."""
    out = []
    for d in dirs:
        for js in sorted(glob.glob(f'{d}/**/fd_*_0.json', recursive=True)):
            stem = js[:-7]
            fr = []
            for k in range(64):
                f = f'{stem}_{k}.dn.f32'
                if not os.path.exists(f):
                    break
                j = json.load(open(f'{stem}_{k}.json'))
                a = np.fromfile(f, np.float32).reshape(j['thermal_h'], j['thermal_w'])
                if (a.shape[0] > a.shape[1]) != (h > w):
                    a = a.T
                if a.shape != (h, w) and resize:
                    a = F.interpolate(torch.from_numpy(np.ascontiguousarray(a))[None, None], size=(h, w),
                                      mode='bilinear', align_corners=False)[0, 0].numpy()
                fr.append(a)
            for k in range(len(fr)):
                if fr[k].shape != (h, w):
                    continue
                lo, hi = np.percentile(fr[k], 1), np.percentile(fr[k], 99)
                st = [fr[max(k - i, 0)] for i in range(nf)]
                out.append(np.clip((np.stack(st, -1) - lo) / max(hi - lo, 0.01), 0, 1).astype(np.float32))
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--param')
    ap.add_argument('--bin')
    ap.add_argument('--pth', help='a plain SRVGGBurst checkpoint instead of --param/--bin')
    ap.add_argument('--tile-weights', action='store_true', help='timing only (see the top)')
    ap.add_argument('--prefix', default='thermal_sr')
    ap.add_argument('--out', required=True)
    ap.add_argument('--calib', nargs='+', required=True, help='fusion dump dirs (real frames)')
    ap.add_argument('--size', nargs='+', default=['160x120', '120x160'], help='WxH, as the app names them')
    ap.add_argument('--quant', nargs='*', default=['160x120'], help='sizes also given int8 / int16 models')
    ap.add_argument('--resize-real', action='store_true', help='MAG160 frames resized to each size (see the top)')
    ap.add_argument('--model-name', help='written into the .json as "model"')
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)

    import litert_torch
    from ai_edge_litert.interpreter import Interpreter
    from ai_edge_quantizer import quantizer, recipe

    cs = read_pth(a.pth) if a.pth else read_ncnn(a.param, a.bin)
    if a.tile_weights:
        cs = tile(*cs)
    m = ThermalSR(*cs).eval()
    print(f'{len(m.convs)} convs, {m.frames} frames, {sum(p.numel() for p in m.parameters()):,} params')

    for size in a.size:
        w, h = map(int, size.split('x'))
        if a.resize_real and size in a.quant:
            raise SystemExit('--resize-real is for fp32 sizes only: no calibration on resized frames')
        data = real_inputs(a.calib, h, w, m.frames, a.resize_real)
        rng = np.random.default_rng(0)
        rng.shuffle(data)
        test, cal = data[:24], data[24:24 + 200]
        print(f'{size}: {len(data)} real frames ({len(cal)} calibration, {len(test)} test)')
        if len(test) < 8 or (size in a.quant and len(cal) < 50):
            raise SystemExit('not enough real frames of this size')

        base = os.path.join(a.out, f'{a.prefix}_{w}x{h}')
        kinds = ('fp32', 'a8w8', 'a16w8') if size in a.quant else ('fp32',)
        sample = torch.from_numpy(test[0])[None]
        litert_torch.convert(m, (sample,)).export(base + '_fp32.tflite')

        it = Interpreter(model_path=base + '_fp32.tflite')
        sig_key = next(iter(it.get_signature_list()))
        in_name = it.get_signature_list()[sig_key]['inputs'][0]
        print('signature', sig_key, it.get_signature_list()[sig_key])

        for name, rcp in (('a8w8', recipe.static_wi8_ai8()), ('a16w8', recipe.static_wi8_ai16())):
            if name not in kinds:
                continue
            qt = quantizer.Quantizer(base + '_fp32.tflite')
            qt.load_quantization_recipe(rcp)
            cr = qt.calibrate({sig_key: [{in_name: x[None]} for x in cal]})
            qt.quantize(cr).export_model(base + f'_{name}.tflite', overwrite=True)

        with torch.no_grad():
            ref = [m(torch.from_numpy(x)[None]).numpy() for x in test]
        io = {}
        for name in kinds:
            p = f'{base}_{name}.tflite'
            run = Interpreter(model_path=p).get_signature_runner(sig_key)
            di = next(iter(run.get_input_details().values()))
            do = next(iter(run.get_output_details().values()))

            def qp(t):
                s, z = t['quantization']
                return {'dtype': np.dtype(t['dtype']).name, 'scale': float(s), 'zero_point': int(z),
                        'shape': [int(v) for v in t['shape']]}
            io[name] = {'in': qp(di), 'out': qp(do)}

            def q(x, t):                        # float → the model's input type
                s, z = t['quantization']
                if not s:
                    return x.astype(t['dtype'])
                i = np.iinfo(t['dtype'])
                return np.clip(np.round(x / s) + z, i.min, i.max).astype(t['dtype'])

            def dq(y, t):
                s, z = t['quantization']
                return (y.astype(np.float32) - z) * s if s else y
            d = np.concatenate([np.abs(dq(next(iter(run(**{in_name: q(x[None], di)}).values())), do) - r).ravel()
                                for x, r in zip(test, ref)]) * 255
            print(f'  {os.path.basename(p):34s} {os.path.getsize(p) / 1e6:5.2f} MB   vs PyTorch: '
                  f'mean {d.mean():.3f}  p99 {np.percentile(d, 99):.2f}  max {d.max():.2f} levels   io {io[name]}')
        if a.model_name:
            io['model'] = a.model_name
        json.dump(io, open(base + '.json', 'w'), indent=1)
        np.save(base + '_test_in.npy', np.stack(test[:4]))
        np.save(base + '_test_out.npy', np.concatenate(ref[:4]))


if __name__ == '__main__':
    main()
