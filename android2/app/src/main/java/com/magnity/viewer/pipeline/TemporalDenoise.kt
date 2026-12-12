package com.magnity.viewer.pipeline

import kotlin.math.abs
import kotlin.math.exp

/**
 * Motion-adaptive temporal IIR — port of enhance.py `_temporal`, rebuilt to cost < 1 ms
 * on 160×120:
 *  - noise σ from a sparse (1/16) MAD sample, refreshed every 8 frames instead of a full
 *    sort per frame;
 *  - exp() replaced by a lookup table;
 *  - the history buffer is reused, nothing is allocated per frame.
 *
 * Per pixel: w = strength · exp(-(d / (k·σ))²), out = w·history + (1-w)·frame. Static
 * pixels average over several frames, moving ones follow the new frame.
 *
 * Ghosting (2.17.6, reports of trails in plain thermal view): low-contrast detail moves by
 * only a few σ per frame, so at k = 3 a pan or a slow object was partly taken for noise and
 * smeared — on a real MAG160 indoor frame 12–22 % of the previous frame stayed visible in a
 * pan. Now k = 2, and σ is not raised by motion: a jump in the |f − avg| sample is held as
 * motion unless it lasts [SIGMA_HOLD] estimates (a pan inflated σ ~1.6×, which widened
 * k·σ further). Together: 3–7 % left in a pan; static noise is cut to ~0.6 instead of ~0.5.
 *
 * Scene cuts (shutter / FFC, a fast pan): when most of the frame jumps at once the
 * history is dropped and σ is NOT updated from that frame. Otherwise the MAD sample taken
 * across the shutter inflates σ, k·σ then calls real motion "static", and the image
 * smears for a second or two after every FFC — the "blurry after shutter" report.
 */
class TemporalDenoise {
    var strength = 0.85f      // max history weight in fully static areas
    var k = 2f                // motion sensitivity, in σ

    private var avg: FloatArray? = null
    private var key = 0
    private var sigma = 0f
    private var frame = 0
    private var held = 0          // estimates in a row held back as motion
    private var sample = FloatArray(0)
    @Volatile private var resetPending = false

    /** The last [apply] dropped its history at a scene cut (shutter / auto-FFC, a fast
     *  pan): whatever else keeps past frames should drop them too. */
    var lastSceneCut = false; private set

    private companion object {
        const val Q_MAX = 6f          // exp(-6) ≈ 0.0025 → treat as full motion beyond
        const val LUT_N = 1024
        /** A new σ estimate above this × σ is taken for motion, not for the noise rising… */
        const val SIGMA_RISE_GATE = 1.25f
        /** …unless it lasts this many estimates (8 frames each): a real rise still gets in. */
        const val SIGMA_HOLD = 8
        const val CUT_SIGMA = 4f      // a sample pixel beyond this many σ counts as changed
        const val CUT_FRACTION = 0.5f // more than this share changed → scene cut
        val LUT = FloatArray(LUT_N) { exp(-(it.toFloat() / (LUT_N - 1)) * Q_MAX) }
    }

    fun reset() { avg = null }

    /** Thread-safe reset: the history is dropped at the start of the next [apply]. */
    fun requestReset() { resetPending = true }

    /**
     * Returns the filtered field. The array is the internal history buffer: read it before
     * the next call and never modify it.
     * @param key anything that invalidates history when it changes (orientation, source)
     */
    fun apply(f: FloatArray, key: Int): FloatArray {
        lastSceneCut = false
        if (resetPending) { resetPending = false; avg = null }
        val a = avg
        if (a == null || a.size != f.size || key != this.key) {
            this.key = key; sigma = 0f; frame = 0; held = 0
            return f.copyOf().also { avg = it }
        }

        // scene-cut check on the same sparse grid, every frame (~1/16 of the pixels)
        val n = f.size / 16
        if (sigma > 0f && n > 0) {
            val lim = CUT_SIGMA * sigma
            var changed = 0
            for (i in 0 until n) {
                val j = i * 16 + (i and 15)
                if (abs(f[j] - a[j]) > lim) changed++
            }
            if (changed > n * CUT_FRACTION) {
                f.copyInto(a)
                lastSceneCut = true
                return a
            }
        }

        if (frame++ % 8 == 0) {
            if (sample.size != n) sample = FloatArray(n)
            for (i in 0 until n) {
                val j = i * 16 + (i and 15)          // stagger the stride so it isn't column-locked
                sample[i] = abs(f[j] - a[j])
            }
            sample.sort()
            val s = 1.4826f * sample[n / 2] + 1e-4f
            when {
                sigma <= 0f -> sigma = s
                s > sigma * SIGMA_RISE_GATE && held + 1 < SIGMA_HOLD -> held++
                else -> { held = 0; sigma = 0.8f * sigma + 0.2f * s }
            }
        }

        val inv = 1f / (k * sigma)
        val lutScale = (LUT_N - 1) / Q_MAX
        val st = strength
        for (i in f.indices) {
            val v = f[i]
            val d = (v - a[i]) * inv
            val q = d * d
            val w = if (q >= Q_MAX) 0f else st * LUT[(q * lutScale).toInt()]
            a[i] = v + w * (a[i] - v)
        }
        return a
    }
}
