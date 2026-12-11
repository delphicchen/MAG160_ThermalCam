#!/usr/bin/env python3
"""A synthetic temperature recording (.mgt, the phone's format — media/ThermalStream.kt) for
trying LibreTherm Desktop without a camera or a phone file: a warm blob circling over a
gradient, sensor-like noise, 25 fps.

  python3 tools/make_test_mgt.py out.mgt [seconds]
"""
import struct, sys, time
import numpy as np

W, H, FPS = 160, 120, 25


def main():
    out = sys.argv[1]
    secs = float(sys.argv[2]) if len(sys.argv) > 2 else 8
    n = int(secs * FPS)
    rng = np.random.default_rng(0)
    y, x = np.mgrid[0:H, 0:W].astype(np.float32)
    base = 22 + 3 * x / W + 1.5 * y / H                     # a wall, warmer to the right
    with open(out, 'wb') as f:
        f.write(b'MAGT' + struct.pack('<HHHHHHqfI', 1, 32, W, H, 0, 0, int(time.time() * 1000), 0.95, n))
        for i in range(n):
            a = 2 * np.pi * i / (4 * FPS)
            cx, cy = W / 2 + 45 * np.cos(a), H / 2 + 30 * np.sin(a)
            t = base + 14 * np.exp(-((x - cx) ** 2 + (y - cy) ** 2) / (2 * 9 ** 2))   # ~36 °C peak
            t += 0.05 * rng.standard_normal(t.shape)
            f.write(struct.pack('<I', i * 1000 // FPS))
            f.write(np.round(t * 100).astype('<i2').tobytes())
    print(f'{out}: {n} frames {W}x{H}')


if __name__ == '__main__':
    main()
