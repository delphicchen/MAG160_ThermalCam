package com.magnity.desktop

/**
 * The phone's display frame interpolation ×2 (app/src/main/cpp/frame_interp.cpp, built into
 * the ltsr library; native/sr/ltsr_jni.cpp forwards to it): the frame half-way between two
 * display frames, the motion estimated on their small thermal fields, the newer frame winning
 * where they disagree. Display only — it carries no measurement. One instance per thread.
 */
class Interp {
    init { ThermalSr.loaded.getOrThrow() }

    /** The last call's {flow ms, warp ms, share of occluded pixels, mean |flow| in field px}. */
    val stats = FloatArray(4)
    private var out = IntArray(0)

    /** [prevField] / [curField]: the two frames' w×h display fields; [lo]..[hi] the newer one's
     *  range; [prevPx] / [curPx] their outW×outH pictures. The in-between picture (this
     *  object's buffer, valid until the next call), or null when the frames are too different
     *  (a scene cut, the shutter, a pan too fast to follow). */
    fun interpolate(
        prevField: FloatArray, curField: FloatArray, w: Int, h: Int, lo: Float, hi: Float,
        prevPx: IntArray, curPx: IntArray, outW: Int, outH: Int,
    ): IntArray? {
        if (out.size != outW * outH) out = IntArray(outW * outH)
        stats.fill(0f)
        return if (nativeInterpolate(prevField, curField, w, h, lo, hi, prevPx, curPx, outW, outH, out, stats)) out else null
    }

    private external fun nativeInterpolate(
        prevField: FloatArray, curField: FloatArray, w: Int, h: Int, lo: Float, hi: Float,
        prevPx: IntArray, curPx: IntArray, outW: Int, outH: Int, out: IntArray, stats: FloatArray,
    ): Boolean
}
