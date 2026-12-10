Wide search's **AI colouring** model (`NcnnGuidedSr`, android2/PLAN_WIDE_COLORIZE.md, stage C3):
the visible-guided thermal network of `fusion_train/guided` (GuidedLite S, 208 k params, 1.8 GMAC —
PLAN_WIDE_COLORIZE.md C5; 2.16-test1..3 had GuidedSR, 756 k params, 6.7 GMAC).

    guided_120x160.{param,bin}   portrait MAG160 frame (network input 120×160)
    guided_160x120.{param,bin}   landscape, and a portrait frame on a side-by-side rig (transposed)

In: the thermal field (display range, 0..1) and the visible luma over the footprint the
registration predicts, at 4×. Out: the thermal field at 4× in that visible crop's geometry —
the network corrects the residual misregistration (parallax of nearer / farther objects, AF and
zoom error) — and its coverage. The export has a fixed shape: one file pair per input size; a
frame size without one (Tiny2C's 256×192) gets the plain wide view.

Bundled 2026-12-08, MagViewer 2.16-test6: `fusion_train/runs/c6_S_ft/ema_0020000.pth` — GuidedLite S
(c5_S 100k with v4b_ft as distillation teacher + 20k calibrated-case fine-tune = c5_S_ft, test4/5)
fine-tuned 20k more with half the batches calibrated and a 5× flow weight on them, so a frame the
registration already lines up is left alone (flat 24.75 → 25.89 dB, shift6 22.25 → 21.63) — exported with

    python fusion_train/scripts/export_guided.py --arch lite --sarg neutral \
        --ckpt fusion_train/runs/c6_S_ft/ema_0020000.pth --w 120 --h 160 --out <dir>   # and --w 160 --h 120

The cost volume is exported as crops / pooling (`CorrShift`, since test5) instead of Unfold / Reduction.
The speed test's `guided_bench/S_int8_120x160` is the same with the body and output stage in int8
(`fusion_train/scripts/quantize_guided.py --keep f4,f1,enc`, calibrated on fusion-dump inputs).

A pair in the app's `files/guided/` overrides these (for testing without rebuilding).
`fusion_train/scripts/check_phone_dump.py --arch lite` compares a phone run (fusion dump with AI colouring
on) with PyTorch on the same inputs.
