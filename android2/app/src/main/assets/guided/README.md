Wide search's **AI colouring** model (`NcnnGuidedSr`, android2/PLAN_WIDE_COLORIZE.md, stage C3):
the visible-guided thermal network of `fusion_train/guided` (GuidedSR, 756 k params, 6.7 GMAC).

    guided_120x160.{param,bin}   portrait MAG160 frame (network input 120×160)
    guided_160x120.{param,bin}   landscape, and a portrait frame on a side-by-side rig (transposed)

In: the thermal field (display range, 0..1) and the visible luma over the footprint the
registration predicts, at 4×. Out: the thermal field at 4× in that visible crop's geometry —
the network corrects the residual misregistration (parallax of nearer / farther objects, AF and
zoom error) — and its coverage. The export has a fixed shape: one file pair per input size; a
frame size without one (Tiny2C's 256×192) gets the plain wide view.

Bundled 2026-12-07, MagViewer 2.16-test1: `fusion_train/runs/v4b_ft/ema_0020000.pth` (v4b 100k +
20k calibrated-case fine-tune, fusion_train/README.md) exported with

    python fusion_train/scripts/export_guided.py --ckpt fusion_train/runs/v4b_ft/ema_0020000.pth \
        --sarg neutral --w 120 --h 160 --out <dir>      # and --w 160 --h 120

A pair in the app's `files/guided/` overrides these (for testing without rebuilding).
`fusion_train/scripts/check_phone_dump.py` compares a phone run (fusion dump with AI colouring
on) with PyTorch on the same inputs.
