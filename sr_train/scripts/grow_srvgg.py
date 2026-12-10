#!/usr/bin/env python3
"""
Grow a trained SRVGGNetCompact / SRVGGBurst into a wider and deeper one that computes the
same output (sr_train/PLAN_V7.md): the warm start of v7, the NPU-sized model, from the
app's v6 — training then only has to use the new room, not relearn the old.

  wider   (Net2WiderNet) each new channel copies an old one: its incoming weights, bias and
          PReLU slope; the layer after it reads the copies with the old channel's weights
          split between them by random shares that sum to 1. Same function, and the copies
          drift apart from the first step because their outgoing weights differ.
  deeper  (Net2DeeperNet) identity layers — a 3×3 conv that passes each channel through and
          a PReLU of slope 1 — spread evenly between the old ones.

Then unfolded into the re-parameterised layout v5 / v6 train in (as rep_fold.py --init) and
checked: the grown plain net must match the old one, and the unfolded one the grown one.

    python scripts/grow_srvgg.py --src v6_full_from_ncnn.pth --feat 96 --conv 12 \\
        --out experiments/pretrained_models/v7_rep_init_f96c12.pth
"""

import argparse
import pathlib
import sys

import torch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from rep_fold import check, load, shape_of  # noqa: E402
from thermal_arch.thermal_v5 import unfold_state_dict  # noqa: E402
from thermal_arch.thermal_v6 import RepSRVGGBurst, SRVGGBurst  # noqa: E402


def layers(sd: dict, n_conv: int):
    """[(conv weight, bias, prelu slope or None)] in order: first, n_conv hidden, last."""
    out = []
    for k in range(n_conv + 2):
        w, b = sd[f'body.{2 * k}.weight'], sd[f'body.{2 * k}.bias']
        a = sd.get(f'body.{2 * k + 1}.weight') if k <= n_conv else None
        out.append([w.clone(), b.clone(), None if a is None else a.clone()])
    return out


def widen(ls, feat: int, gen: torch.Generator):
    old = ls[0][0].shape[0]
    if feat < old:
        raise SystemExit(f'cannot narrow {old} → {feat}')
    g = torch.cat([torch.arange(old), torch.randint(0, old, (feat - old,), generator=gen)])
    # per new channel, its share of the old channel's outgoing weight (shares of a group sum to 1)
    share = torch.rand(feat, generator=gen) + 0.5
    tot = torch.zeros(old).index_add_(0, g, share)
    share = share / tot[g]
    for k, (w, b, a) in enumerate(ls):
        if k > 0:                                  # reads the widened layer before it
            w = w[:, g] * share.view(1, -1, 1, 1)
        if k < len(ls) - 1:                        # writes a hidden (widened) layer
            w, b = w[g], b[g]
            a = a[g]
        ls[k] = [w, b, a]
    return ls


def deepen(ls, n_conv: int):
    old = len(ls) - 2
    if n_conv < old:
        raise SystemExit(f'cannot drop layers {old} → {n_conv}')
    add = n_conv - old
    feat = ls[0][0].shape[0]
    ident = torch.zeros(feat, feat, 3, 3)
    ident[torch.arange(feat), torch.arange(feat), 1, 1] = 1.0
    # after which hidden layers (0 = the first conv) the identity layers go, evenly spread
    at = [round((i + 1) * (old + 1) / (add + 1)) - 1 for i in range(add)]
    out = []
    for k, layer in enumerate(ls):
        out.append(layer)
        for _ in range(at.count(k)):
            out.append([ident.clone(), torch.zeros(feat), torch.ones(feat)])
    return out


def to_sd(ls) -> dict:
    sd = {}
    for k, (w, b, a) in enumerate(ls):
        sd[f'body.{2 * k}.weight'], sd[f'body.{2 * k}.bias'] = w.contiguous(), b.contiguous()
        if a is not None:
            sd[f'body.{2 * k + 1}.weight'] = a.contiguous()
    return sd


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--src', required=True, help='plain SRVGGNetCompact / SRVGGBurst checkpoint')
    ap.add_argument('--feat', type=int, required=True)
    ap.add_argument('--conv', type=int, required=True, help='hidden convs (v6: 10)')
    ap.add_argument('--out', required=True)
    ap.add_argument('--plain-out', default=None, help='also save the grown plain net here')
    ap.add_argument('--seed', type=int, default=0)
    a = ap.parse_args()

    sd = load(a.src, None)
    shape = shape_of(sd, rep=False)
    src = SRVGGBurst(**shape).eval()
    src.load_state_dict(sd, strict=True)
    gen = torch.Generator().manual_seed(a.seed)
    grown = to_sd(deepen(widen(layers(sd, shape['num_conv']), a.feat, gen), a.conv))
    gshape = dict(shape, num_feat=a.feat, num_conv=a.conv)
    plain = SRVGGBurst(**gshape).eval()
    plain.load_state_dict(grown, strict=True)
    with torch.no_grad():
        x = torch.rand(2, shape['num_in_ch'], 24, 32)
        y0, y1 = src(x), plain(x)
    err = float((y0 - y1).abs().max() / y0.abs().max().clamp_min(1.0))
    print(f'{shape["num_feat"]}/{shape["num_conv"]} → {a.feat}/{a.conv} | '
          f'max |old - grown| (relative) = {err:.2e}')
    if err > 1e-4:
        print('FAIL: the grown net does not compute the old one — not writing', a.out)
        return 1

    rep_sd = unfold_state_dict(grown)
    rep = RepSRVGGBurst(**gshape).eval()
    rep.load_state_dict(rep_sd, strict=True)
    err = check(rep, plain, gshape['num_in_ch'])
    print(f'unfolded | max |rep - plain| (relative) = {err:.2e}')
    if err > 1e-4:
        print('FAIL: the unfolded net disagrees — not writing', a.out)
        return 1
    pathlib.Path(a.out).parent.mkdir(parents=True, exist_ok=True)
    torch.save({'params': rep_sd, 'params_ema': rep_sd}, a.out)
    if a.plain_out:
        torch.save({'params': grown, 'params_ema': grown}, a.plain_out)
    n = sum(v.numel() for v in grown.values())
    print(f'wrote {a.out} ({n:,} params)')
    return 0


if __name__ == '__main__':
    sys.exit(main())
