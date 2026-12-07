"""Re-create the app's wide-search view (Fusion.composeWide) from a fusion dump, for before/after
comparisons of the guided-SR work.

A dump (drawer → fusion debug dump) is fd_<stamp>_<k>.{f32,dn.f32,u8,json}: the oriented thermal
field, the upright visible luma and the registration the app used. This script averages the
burst's denoised fields, stretches them 1–99 % (the app's display range), colours them, scales
them ×4 (bicubic: a stand-in for the app's SR) and pastes them into the footprint the
registration gives — the same mapping as composeWide at view 1:
    footprint centre (0.5+dx, 0.5+dy), half-size 0.5/zoom, in upright-visible normalised coords.

Each output PNG has two panels: the composite as the app draws it, and the same with the visible
frame's Canny edges drawn over the thermal inset (cyan), where misregistration is easy to see.
--invz renders a third panel at another distance on the calibration curve stored in the dump.
--field takes an (H, W) or (2, H, W) .npy in footprint coordinates (a guided-SR output: field,
optional coverage alpha) and draws it instead of the bicubic thermal.

usage: render_wide.py DUMP_DIR [--stem fd_..._] [--out DIR] [--strength 0.7] [--invz Z] [--field F.npy]
"""
import argparse, glob, json, os
import cv2
import numpy as np


def load(dump_dir, stem):
    files = sorted(glob.glob(os.path.join(dump_dir, stem + '*.json')),
                   key=lambda p: int(p.rsplit('_', 1)[1].split('.')[0]))
    meta = json.load(open(files[0]))
    tw, th, vw, vh = meta['thermal_w'], meta['thermal_h'], meta['visible_w'], meta['visible_h']
    fields = []
    for f in files:
        p = f[:-5] + '.dn.f32'
        if not os.path.exists(p):
            p = f[:-5] + '.f32'
        fields.append(np.fromfile(p, '<f4').reshape(th, tw))
    vis = np.fromfile(files[-1][:-5] + '.u8', np.uint8).reshape(vh, vw)
    return meta, np.mean(fields, axis=0), vis


def colour(field, alpha=None):
    lo, hi = np.percentile(field, (1, 99))
    g = (np.clip((field - lo) / max(hi - lo, 1e-6), 0, 1) * 255).astype(np.uint8)
    return cv2.applyColorMap(g, cv2.COLORMAP_INFERNO)


def compose(vis, therm_bgr, zoom, dx, dy, strength, alpha=None):
    """composeWide at view 1: grey visible base, thermal blended inside its footprint."""
    vh, vw = vis.shape
    out = cv2.cvtColor(vis, cv2.COLOR_GRAY2BGR).astype(np.float32)
    th, tw = therm_bgr.shape[:2]
    nx = (np.arange(vw) + 0.5) / vw
    ny = (np.arange(vh) + 0.5) / vh
    tx = ((nx - 0.5 - dx) * zoom + 0.5) * tw - 0.5          # thermal pixel per visible column
    ty = ((ny - 0.5 - dy) * zoom + 0.5) * th - 0.5
    mx, my = np.meshgrid(tx.astype(np.float32), ty.astype(np.float32))
    inside = (mx >= -0.5) & (mx <= tw - 0.5) & (my >= -0.5) & (my <= th - 0.5)
    t = cv2.remap(therm_bgr, mx, my, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE).astype(np.float32)
    a = np.where(inside, strength, 0.0).astype(np.float32)
    if alpha is not None:
        a *= cv2.remap(alpha.astype(np.float32), mx, my, cv2.INTER_LINEAR, borderValue=0)
    out = out * (1 - a[..., None]) + t * a[..., None]
    x0, x1 = np.flatnonzero(inside.any(0))[[0, -1]] if inside.any() else (0, 0)
    y0, y1 = np.flatnonzero(inside.any(1))[[0, -1]] if inside.any() else (0, 0)
    out = out.astype(np.uint8)
    cv2.rectangle(out, (int(x0), int(y0)), (int(x1), int(y1)), (224, 224, 224), 1)
    return out, inside


def with_edges(img, vis, inside):
    e = cv2.Canny(cv2.GaussianBlur(vis, (0, 0), 1.2), 50, 140) > 0
    o = img.copy()
    o[e & inside] = (255, 255, 0)
    return o


def curve_at(meta, invz):
    """(dx, dy) at invZ from the dump's calibration samples (least-squares line in 1/Z)."""
    s = np.array([[c['invZ'], c['dx'], c['dy']] for c in meta['calib']], np.float64)
    A = np.c_[np.ones(len(s)), s[:, 0]]
    kx = np.linalg.lstsq(A, s[:, 1], rcond=None)[0]
    ky = np.linalg.lstsq(A, s[:, 2], rcond=None)[0]
    return kx[0] + kx[1] * invz, ky[0] + ky[1] * invz


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('dump_dir')
    ap.add_argument('--stem', help='fd_<stamp>_ prefix; default: every burst in the folder')
    ap.add_argument('--out', default='render_wide_out')
    ap.add_argument('--strength', type=float, default=0.7)
    ap.add_argument('--invz', type=float)
    ap.add_argument('--field')
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    stems = [a.stem] if a.stem else sorted({os.path.basename(p).rsplit('_', 1)[0] + '_'
                                            for p in glob.glob(os.path.join(a.dump_dir, 'fd_*_0.json'))})
    for stem in stems:
        meta, field, vis = load(a.dump_dir, stem)
        alpha = None
        if a.field:
            f = np.load(a.field)
            field, alpha = (f[0], f[1]) if f.ndim == 3 else (f, None)
            tb = colour(field)
        else:
            tb = colour(field)
            tb = cv2.resize(tb, (tb.shape[1] * 4, tb.shape[0] * 4), interpolation=cv2.INTER_CUBIC)
        z, dx, dy = meta['zoom'], meta['dx'], meta['dy']
        img, inside = compose(vis, tb, z, dx, dy, a.strength, alpha)
        panels = [img, with_edges(img, vis, inside)]
        label = f'{meta.get("distance_source", "?")} invZ {meta["invZ"]:.2f}  zoom {z:.2f} dx {dx:+.3f} dy {dy:+.3f}'
        if a.invz is not None and meta.get('calib'):
            cdx, cdy = curve_at(meta, a.invz)
            i2, in2 = compose(vis, tb, z, cdx, cdy, a.strength, alpha)
            panels.append(with_edges(i2, vis, in2))
            label += f'  | 3rd: invZ {a.invz:.2f} dx {cdx:+.3f} dy {cdy:+.3f}'
        sheet = np.hstack(panels)
        cv2.putText(sheet, label, (8, 20), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (0, 255, 0), 1, cv2.LINE_AA)
        p = os.path.join(a.out, stem.rstrip('_') + '.png')
        cv2.imwrite(p, sheet)
        print(p)


if __name__ == '__main__':
    main()
