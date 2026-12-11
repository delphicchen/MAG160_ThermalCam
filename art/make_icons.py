"""Build the app icons from the two 2048 × 2048 masters in this folder.

    python make_icons.py            (needs numpy and Pillow; run from anywhere)

Phone (icon_phone_master.jpg) → android2/app/src/main/res/mipmap-xxxhdpi/ic_launcher_fg.png, the
adaptive icon's foreground (108 dp = 432 px). The launcher draws the outline with its own mask
(circle, squircle, rounded square), so only the tile's inside is used: the artwork centred, its
farthest point (the diagonal line's tips) inside the 72 dp the masks show; everything outside
the tile's inside — its corners, the margin for parallax — is the tile's own fill, a gradient
fitted to it. The background colour (colors.xml ic_launcher_background) is that fill's mean.

Desktop (icon_desktop_master.jpg) → the whole rounded tile, its gradient frame included, with a
transparent outside: android2/desktop/src/main/resources/icon.png (256 px: the window, the Linux
menu) and android2/desktop/packaging/windows/launcher/LibreTherm.ico (16 … 256 px).
"""
from pathlib import Path

import numpy as np
from PIL import Image

HERE = Path(__file__).resolve().parent
ANDROID = HERE.parent / "android2"

# measured on the masters: the tile's outer edge (x0, y0, x1, y1), its corner radius and frame
PHONE_TILE, PHONE_R, PHONE_FRAME = (340, 341, 1706, 1706), 275, 22
DESK_TILE, DESK_R = (376, 375, 1672, 1671), 274
# the phone artwork's farthest point from the tile centre (the diagonal line's tips), px
PHONE_REACH = 615


def rounded_rect(h, w, x0, y0, x1, y1, r, ss=4):
    """Coverage 0…1 of the rounded rectangle, anti-aliased by ss × ss supersampling."""
    ys = (np.arange(h * ss) + 0.5) / ss
    xs = (np.arange(w * ss) + 0.5) / ss
    X, Y = np.meshgrid(xs, ys)
    cx = np.clip(X, x0 + r, x1 - r)
    cy = np.clip(Y, y0 + r, y1 - r)
    inside = ((X - cx) ** 2 + (Y - cy) ** 2 <= r * r) & (X >= x0) & (X <= x1) & (Y >= y0) & (Y <= y1)
    return inside.reshape(h, ss, w, ss).mean((1, 3))


def phone():
    a = np.asarray(Image.open(HERE / "icon_phone_master.jpg").convert("RGB")).astype(np.float64)
    h, w, _ = a.shape
    x0, y0, x1, y1 = PHONE_TILE
    cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
    f = PHONE_FRAME
    inner = rounded_rect(h, w, x0 + f, y0 + f, x1 - f, y1 - f, PHONE_R - f, ss=2)
    # the tile's fill: inside, dark and unsaturated (not the artwork) → a linear gradient
    sat = a.max(2) - a.min(2)
    fill = (inner > 0.99) & (sat < 35) & (a.mean(2) < 80)
    Y, X = np.nonzero(fill)
    A = np.stack([np.ones_like(X), X, Y], 1).astype(np.float64)
    coef = np.linalg.lstsq(A, a[Y, X], rcond=None)[0]                     # 3 × RGB
    # the layer: 108 dp with the visible 72 dp reaching PHONE_REACH × 36/33 from the centre
    half_vis = PHONE_REACH * 36 / 33
    half = half_vis * 54 / 36
    n = 1890                                                              # layer, master px
    gx = cx - half + (np.arange(n) + 0.5) * (2 * half / n)
    gy = cy - half + (np.arange(n) + 0.5) * (2 * half / n)
    GX, GY = np.meshgrid(gx, gy)
    grad = coef[0] + GX[..., None] * coef[1] + GY[..., None] * coef[2]
    ix = np.clip(GX.astype(int), 0, w - 1); iy = np.clip(GY.astype(int), 0, h - 1)
    # the master where the tile's inside is, eased into the gradient over its last few pixels
    k = rounded_rect(h, w, x0 + f + 6, y0 + f + 6, x1 - f - 6, y1 - f - 6, PHONE_R - f - 6, ss=2)[iy, ix][..., None]
    layer = a[iy, ix] * k + grad * (1 - k)
    out = Image.fromarray(np.clip(layer + 0.5, 0, 255).astype(np.uint8)).resize((432, 432), Image.LANCZOS)
    out.save(ANDROID / "app/src/main/res/mipmap-xxxhdpi/ic_launcher_fg.png", optimize=True)
    mean = np.clip(np.asarray(out, np.float64).reshape(-1, 3)[:432 * 20].mean(0), 0, 255).astype(int)
    hexc = "#%02X%02X%02X" % tuple(mean)
    colors = ANDROID / "app/src/main/res/values/colors.xml"
    s = colors.read_text()
    import re
    s2 = re.sub(r'(<color name="ic_launcher_background">)#[0-9A-Fa-f]{6}(</color>)', r"\g<1>" + hexc + r"\g<2>", s)
    colors.write_text(s2)
    print("phone: ic_launcher_fg.png 432 px, background", hexc)


def desktop():
    a = Image.open(HERE / "icon_desktop_master.jpg").convert("RGB")
    w, h = a.size
    x0, y0, x1, y1 = DESK_TILE
    alpha = rounded_rect(h, w, x0, y0, x1 + 1, y1 + 1, DESK_R, ss=2)
    rgba = np.dstack([np.asarray(a), (alpha * 255 + 0.5).astype(np.uint8)])
    tile = Image.fromarray(rgba, "RGBA").crop((x0, y0, x1 + 1, y1 + 1))
    tile.resize((256, 256), Image.LANCZOS).save(ANDROID / "desktop/src/main/resources/icon.png", optimize=True)
    big = tile.resize((1024, 1024), Image.LANCZOS)
    big.save(ANDROID / "desktop/packaging/windows/launcher/LibreTherm.ico",
             sizes=[(16, 16), (20, 20), (24, 24), (32, 32), (40, 40), (48, 48), (64, 64), (128, 128), (256, 256)])
    print("desktop: icon.png 256 px, LibreTherm.ico 16…256 px")


if __name__ == "__main__":
    phone()
    desktop()
