package com.magnity.viewer.pipeline

/**
 * Display frame interpolation ×2 (native, `cpp/frame_interp.cpp`): the frame half-way
 * between two finished display frames. The motion is estimated on the small thermal field
 * the frames were upscaled from (16× fewer pixels than the picture), and each display
 * frame is sampled half-way along it, so the upscaler never runs on the in-between frame.
 * Where the two half-way samples disagree (something moved in front of something else)
 * the newer frame wins, which keeps moving edges from leaving a ghost.
 *
 * Display only: an in-between frame carries no measurement of its own.
 * One instance per calling thread (it reuses its output buffer).
 */
class FrameInterp {

    companion object {
        init {
            System.loadLibrary("magviewer_ncnn")
        }
    }

    /** The last call's {flow ms, warp ms, share of occluded pixels, mean |flow| in field px}. */
    val stats = FloatArray(4)
    private var out = IntArray(0)

    /**
     * [prevField] / [curField]: the w×h °C fields of the two frames; [lo]..[hi] the newer
     * frame's display range. [prevPx] / [curPx]: their outW×outH ARGB pixels. Returns the
     * in-between frame's pixels — this object's buffer, valid until the next call — or
     * null when the two frames are too different to interpolate (a scene cut, the
     * shutter, a pan too fast to follow).
     */
    fun interpolate(
        prevField: FloatArray, curField: FloatArray, w: Int, h: Int, lo: Float, hi: Float,
        prevPx: IntArray, curPx: IntArray, outW: Int, outH: Int,
    ): IntArray? {
        if (out.size != outW * outH) out = IntArray(outW * outH)
        stats.fill(0f)
        return if (nativeInterpolate(prevField, curField, w, h, lo, hi, prevPx, curPx,
                                     outW, outH, out, stats)) out else null
    }

    private external fun nativeInterpolate(
        prevField: FloatArray, curField: FloatArray, w: Int, h: Int, lo: Float, hi: Float,
        prevPx: IntArray, curPx: IntArray, outW: Int, outH: Int, out: IntArray,
        stats: FloatArray,
    ): Boolean
}
