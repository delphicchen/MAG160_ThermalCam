// The thermal SR model's pre- and post-processing, shared by the phone (ncnn_upscaler.cpp)
// and the desktop app (android2/desktop/native/sr): normalisation into the network's 0..1,
// and the range guard + palette on the way out (see ncnn_upscaler.cpp's header comment).
// [S] is the caller's session: it carries gmin / gmax (neighbourRange's output) and the
// tx0 / tx1 / tfx column taps.
#pragma once

#include <algorithm>
#include <vector>

namespace srcore {

/** Range guard slack, in the network's 0..1 display units: 1 % of the colour bar. */
constexpr float GUARD_MARGIN = 0.01f;

/** [mn, mx] of each pixel's 3×3 neighbourhood, the window clipped at the border. */
inline void neighbourRange(const float* x, int w, int h, std::vector<float>& mn, std::vector<float>& mx) {
    mn.resize((size_t)w * h);
    mx.resize((size_t)w * h);
    for (int y = 0; y < h; y++) {
        const int ya = std::max(0, y - 1), yb = std::min(h - 1, y + 1);
        for (int i = 0; i < w; i++) {
            const int xa = std::max(0, i - 1), xb = std::min(w - 1, i + 1);
            float lo = x[ya * w + xa], hi = lo;
            for (int yy = ya; yy <= yb; yy++) {
                for (int xx = xa; xx <= xb; xx++) {
                    const float v = x[yy * w + xx];
                    lo = std::min(lo, v);
                    hi = std::max(hi, v);
                }
            }
            mn[y * w + i] = lo;
            mx[y * w + i] = hi;
        }
    }
}

/** Bilinear ×4 taps of output index o on an n-long axis, as PyTorch (align_corners=False). */
inline void tap4(int o, int n, int& i0, int& i1, float& f) {
    float s = (o + 0.5f) * 0.25f - 0.5f;
    if (s < 0.f) s = 0.f;
    i0 = (int)s;
    i1 = i0 + (i0 < n - 1 ? 1 : 0);
    f = s - (float)i0;
}

/** (v - lo) / (hi - lo) clamped to 0..1, every [stride]-th float of [dst]. */
inline void normalise(const float* src, int n, float lo, float inv, float* dst, int stride) {
    for (int i = 0; i < n; i++) {
        float t = (src[i] - lo) * inv;
        dst[(size_t)i * stride] = t < 0.f ? 0.f : (t > 1.f ? 1.f : t);
    }
}

/**
 * Network output (0..1, 4× [w]×[h]; RGB models averaged) → ARGB through [lut], each pixel
 * clamped by the range guard (see the top of the file) to the bilinearly upsampled 3×3
 * min / max that [neighbourRange] left in the session.
 */
template <class S, class Px>
void guardPalette(S* s, const float* o0, const float* o1, const float* o2, int w, int h,
                  const Px* lut, Px* argb) {
    const int ow = w * 4, oh = h * 4;
    s->tx0.resize(ow);
    s->tx1.resize(ow);
    s->tfx.resize(ow);
    for (int ox = 0; ox < ow; ox++) tap4(ox, w, s->tx0[ox], s->tx1[ox], s->tfx[ox]);
    const float* gmn = s->gmin.data();
    const float* gmx = s->gmax.data();
    for (int oy = 0; oy < oh; oy++) {
        int y0, y1;
        float fy;
        tap4(oy, h, y0, y1, fy);
        const float* mn0 = gmn + y0 * w; const float* mn1 = gmn + y1 * w;
        const float* mx0 = gmx + y0 * w; const float* mx1 = gmx + y1 * w;
        for (int ox = 0; ox < ow; ox++) {
            const int i = oy * ow + ox;
            const int x0 = s->tx0[ox], x1 = s->tx1[ox];
            const float fx = s->tfx[ox];
            const float top = mx0[x0] + fx * (mx0[x1] - mx0[x0]);
            const float vhi = top + fy * (mx1[x0] + fx * (mx1[x1] - mx1[x0]) - top) + GUARD_MARGIN;
            const float bot = mn0[x0] + fx * (mn0[x1] - mn0[x0]);
            const float vlo = bot + fy * (mn1[x0] + fx * (mn1[x1] - mn1[x0]) - bot) - GUARD_MARGIN;
            float v = o1 ? (o0[i] + o1[i] + o2[i]) * (1.0f / 3.0f) : o0[i];
            v = v > vhi ? vhi : (v < vlo ? vlo : v);
            v = v < 0.f ? 0.f : (v > 1.f ? 1.f : v);
            argb[i] = lut[(int)(v * 255.0f + 0.5f)];
        }
    }
}

}  // namespace srcore
