package com.magnity.desktop

import com.magnity.viewer.pipeline.DetailEnhance
import com.magnity.viewer.pipeline.ImageOps
import com.magnity.viewer.pipeline.Palettes
import com.magnity.viewer.pipeline.TemporalDenoise

/** How a frame is drawn (the phone's names: Palettes, display γ, auto range, Denoise, DDE). */
data class Look(
    val palette: String = "ironbow",
    val gamma: Float = 1f,
    val auto: Boolean = true,
    /** The manual range, °C (used when [auto] is off). */
    val lo: Float = 20f,
    val hi: Float = 40f,
    val denoise: Boolean = true,
    val dde: Boolean = false,
    /** Bicubic ×[Renderer.SCALE] before the palette; off = the sensor's pixels. */
    val smooth: Boolean = true,
)

/** One frame as drawn: the raw field for the readouts, the picture, the range it used. */
class Rendered(
    val index: Int, val tMs: Long,
    val raw: FloatArray, val w: Int, val h: Int,
    val argb: IntArray, val pw: Int, val ph: Int,
    val lo: Float, val hi: Float,
    val min: Float, val max: Float, val minPos: Int, val maxPos: Int,
) {
    /** °C at sensor pixel (x, y), or null off the grid. */
    fun at(x: Int, y: Int): Float? = if (x in 0 until w && y in 0 until h) raw[y * w + x] else null

    /** The phone's centre readout: the mean of the four middle pixels. */
    fun center(): Float {
        val x0 = (w - 1) / 2; val x1 = w / 2; val y0 = (h - 1) / 2; val y1 = h / 2
        return (raw[y0 * w + x0] + raw[y0 * w + x1] + raw[y1 * w + x0] + raw[y1 * w + x1]) / 4f
    }
}

/**
 * Frame → picture with the phone's own pipeline code (shared sources): temporal denoise
 * (history rebuilt from the frames before a seek, as the phone's playback does), the auto
 * range, DDE, the palette with γ. Readouts always come from the raw field. One thread.
 */
class Renderer {
    private val denoise = TemporalDenoise()
    private val dde = DetailEnhance()
    /** The last frame fed to [denoise] and whose frames they were (a file or a camera); a
     *  seek elsewhere, or another source, rebuilds its history. */
    private var filteredUpTo = -2
    private var filteredFrom: Any? = null

    fun render(f: MgtFile, index: Int, look: Look): Rendered {
        val idx = index.coerceIn(0, f.frameCount - 1)
        val fr = f.frame(idx)
        if (look.denoise && (idx != filteredUpTo + 1 || f !== filteredFrom)) {
            denoise.reset(); dde.reset()
            for (j in maxOf(0, idx - WARM_FRAMES) until idx) denoise.apply(f.frame(j).temps, 0)
        }
        filteredUpTo = if (look.denoise) idx else -2
        filteredFrom = f
        return draw(fr.temps, f.width, f.height, look, idx, fr.tMs)
    }

    /** Frame [n] of a live [source]: the denoiser runs on from the frame before. */
    fun renderLive(source: Any, t: FloatArray, w: Int, h: Int, n: Int, tMs: Long, look: Look): Rendered {
        if (source !== filteredFrom || !look.denoise || filteredUpTo < 0) { denoise.reset(); dde.reset() }
        filteredUpTo = if (look.denoise) n else -2
        filteredFrom = source
        return draw(t, w, h, look, n, tMs)
    }

    private fun draw(t: FloatArray, w: Int, h: Int, look: Look, idx: Int, tMs: Long): Rendered {
        var mn = Float.MAX_VALUE; var mx = -Float.MAX_VALUE; var mnI = 0; var mxI = 0
        for (p in t.indices) {
            val v = t[p]
            if (v < mn) { mn = v; mnI = p }
            if (v > mx) { mx = v; mxI = p }
        }
        val shown = if (look.denoise) denoise.apply(t, 0).copyOf() else t
        val (lo, hi) = if (look.auto) ImageOps.autoRange(shown, MIN_SPAN)
                       else look.lo to maxOf(look.hi, look.lo + 0.1f)
        val disp = if (look.dde) dde.apply(shown, w, h, lo, hi) else shown
        val s = if (look.smooth) SCALE else 1
        val up = if (s > 1) ImageOps.resizeBicubic(disp, w, h, w * s, h * s) else disp
        val lut = Palettes.lut(look.palette, look.gamma)
        val k = 255f / (hi - lo)
        val argb = IntArray(up.size) { i ->
            val v = ((up[i] - lo) * k + 0.5f).toInt()
            lut[if (v < 0) 0 else if (v > 255) 255 else v]
        }
        return Rendered(idx, tMs, t, w, h, argb, w * s, h * s, lo, hi, mn, mx, mnI, mxI)
    }

    companion object {
        /** Display upscale when [Look.smooth] (D2 brings Thermal SR in its place). */
        const val SCALE = 4
        /** The phone's default narrowest auto range, °C (ViewerViewModel.DEFAULT_MIN_SPAN). */
        const val MIN_SPAN = 1.0f
        /** Frames fed to the denoiser before a frame reached by a seek. */
        const val WARM_FRAMES = 8
    }
}
