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

Bundled 2026-12-08, MagViewer 2.16-test4 (test5: the same weights, the cost volume exported as
crops / pooling — `CorrShift` — instead of Unfold / Reduction): `fusion_train/runs/c5_S_ft/ema_0020000.pth` (GuidedLite S
100k with v4b_ft as distillation teacher + 20k calibrated-case fine-tune) exported with

    python fusion_train/scripts/export_guided.py --arch lite --sarg neutral \
        --ckpt fusion_train/runs/c5_S_ft/ema_0020000.pth --w 120 --h 160 --out <dir>   # and --w 160 --h 120

A pair in the app's `files/guided/` overrides these (for testing without rebuilding).
`fusion_train/scripts/check_phone_dump.py --arch lite` compares a phone run (fusion dump with AI colouring
on) with PyTorch on the same inputs.
