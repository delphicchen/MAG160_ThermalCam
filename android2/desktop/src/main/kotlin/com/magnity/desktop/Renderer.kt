package com.magnity.desktop

import com.magnity.viewer.pipeline.DetailEnhance
import com.magnity.viewer.pipeline.ImageOps
import com.magnity.viewer.pipeline.Palettes
import com.magnity.viewer.pipeline.TemporalDenoise
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/** How a frame is drawn (the phone's names: Palettes, display γ, auto range, Denoise, DDE). */
data class Look(
    val palette: String = "ironbow",
    val gamma: Float = 1f,
    /** AUTO γ (the phone's colour-bar AUTO): γ follows the scene so its median temperature
     *  gets the palette's middle colour; [gamma] is the manual one. */
    val autoGamma: Boolean = false,
    /** The picture turned [rotation]° clockwise (0/90/180/270), then mirrored left–right —
     *  the phone's order. Readouts, marks, snapshots and recordings use the turned grid. */
    val rotation: Int = 0,
    val mirror: Boolean = false,
    val auto: Boolean = true,
    /** The manual range, °C (used when [auto] is off). */
    val lo: Float = 20f,
    val hi: Float = 40f,
    val denoise: Boolean = true,
    val dde: Boolean = false,
    /** Frame interpolation ×2 (Interp): an in-between picture between real frames. */
    val interp: Boolean = false,
    /** Bicubic ×[Renderer.SCALE] before the palette; off = the sensor's pixels. */
    val smooth: Boolean = true,
    /** Thermal SR ×4 (ThermalSr) in place of [smooth], where it can run. */
    val sr: Boolean = true,
    /** The device for [sr]: ThermalSr.AUTO, ThermalSr.CPU or a Vulkan GPU's index. */
    val srGpu: Int = ThermalSr.AUTO,
    /** Which model (ThermalSr.MODELS): v6, light; v7, sharper, for a discrete GPU. */
    val srModel: String = "v6",
    /** Read at [emissivity] (and [reflected] °C surroundings) instead of the file's or the
     *  camera's own ε — converted here, nothing is sent to the camera (Emissivity). */
    val emisCustom: Boolean = false,
    val emissivity: Float = 1f,
    val reflected: Float = 20f,
)

/** One frame as drawn: the raw field for the readouts, the picture, the range it used. */
class Rendered(
    val index: Int, val tMs: Long,
    val raw: FloatArray, val w: Int, val h: Int,
    val argb: IntArray, val pw: Int, val ph: Int,
    val lo: Float, val hi: Float,
    val min: Float, val max: Float, val minPos: Int, val maxPos: Int,
    /** How it was upscaled: "SR · <device> · ms", or why Thermal SR could not run; "" when off. */
    val srNote: String = "",
    /** The emissivity [raw] is read at (the custom one, or the source's own). */
    val emissivity: Float = 1f,
    /** The w × h field the picture was drawn from (after denoise and DDE): frame
     *  interpolation's motion is estimated on it. */
    val field: FloatArray = raw,
    /** The γ the picture was drawn with ([Look.gamma], or AUTO γ's pick). */
    val gamma: Float = 1f,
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

    /** Thermal SR: the session (made on first use, again when the device changes), why it
     *  can't run, and the fields before this one for a multi-frame model, newest first —
     *  dropped on a seek, a new source or a scene cut, as the phone does. */
    private var sr: ThermalSr.Session? = null
    private var srFor = ""                     // the Look.srGpu / srModel [sr] was made for
    private var srFailed: String? = null
    private var srFailedFor = ""
    private val srHistory = ArrayDeque<FloatArray>()
    private var srLast = -2
    private var srFrom: Any? = null

    /** The orientation the filters' history was built in: another one starts them over. */
    private var orientedAs = -1
    /** AUTO γ's glide (as the phone's updateAutoGamma); snapped again for each new source. */
    private var gammaGlide = 1f
    private var gammaAt = 0L
    private var gammaFrom: Any? = null

    fun render(f: MgtFile, index: Int, look: Look): Rendered {
        val idx = index.coerceIn(0, f.frameCount - 1)
        val fr = f.frame(idx)
        val turned = orientationChanged(look)
        if (look.denoise && (idx != filteredUpTo + 1 || f !== filteredFrom || turned)) {
            denoise.reset(); dde.reset()
            for (j in maxOf(0, idx - WARM_FRAMES) until idx)
                denoise.apply(orient(withEmissivity(f.frame(j).temps, f.emissivity, look), f.width, f.height, look), 0)
        }
        filteredUpTo = if (look.denoise) idx else -2
        filteredFrom = f
        val (ow, oh) = orientedSize(f.width, f.height, look)
        return draw(orient(withEmissivity(fr.temps, f.emissivity, look), f.width, f.height, look), ow, oh, look, idx, fr.tMs, f, f.emissivity)
    }

    /** Frame [n] of a live [source] (its temperatures read at [baseEmissivity]): the denoiser
     *  runs on from the frame before. */
    fun renderLive(source: Any, t: FloatArray, w: Int, h: Int, n: Int, tMs: Long, look: Look, baseEmissivity: Float = 1f): Rendered {
        val turned = orientationChanged(look)
        if (source !== filteredFrom || !look.denoise || filteredUpTo < 0 || turned) { denoise.reset(); dde.reset() }
        filteredUpTo = if (look.denoise) n else -2
        filteredFrom = source
        val (ow, oh) = orientedSize(w, h, look)
        return draw(orient(withEmissivity(t, baseEmissivity, look), w, h, look), ow, oh, look, n, tMs, source, baseEmissivity)
    }

    /** True once when [look]'s orientation differs from the last frame's: the denoiser, DDE
     *  and the SR history were built on the other grid. */
    private fun orientationChanged(look: Look): Boolean {
        val key = look.rotation * 2 + (if (look.mirror) 1 else 0)
        if (key == orientedAs) return false
        val first = orientedAs < 0
        orientedAs = key
        srHistory.clear()
        return !first
    }

    /** AUTO γ: the median's place m in the range gets the middle colour, m^(1/γ) = ½ →
     *  γ = ln m / ln ½, m held to 0.25..0.71 (γ 2 … ½); glides (τ 1 s) and moves in 0.05
     *  steps — the phone's updateAutoGamma. */
    private fun autoGamma(a: FloatArray, lo: Float, hi: Float, from: Any): Float {
        val med = ImageOps.percentileRange(a, 50f, 50f).first
        val m = ((med - lo) / (hi - lo)).coerceIn(0.25f, 0.71f)
        val target = ln(m) / ln(0.5f)
        val now = System.nanoTime()
        if (gammaAt == 0L || from !== gammaFrom) gammaGlide = target
        else gammaGlide += (1f - exp(-((now - gammaAt) / 1e9f).coerceIn(0f, 1f) / GAMMA_TAU_S)) * (target - gammaGlide)
        gammaAt = now; gammaFrom = from
        return (gammaGlide * 20f).roundToInt() / 20f
    }

    /** The SR session for [look]'s device, or null with the reason left in [srFailed]. */
    private fun srSession(look: Look): ThermalSr.Session? {
        val want = "${look.srModel}/${look.srGpu}"
        sr?.let { s -> if (srFor == want) return s; s.close(); sr = null }
        if (srFailed != null && srFailedFor == want) return null
        return runCatching {
            ThermalSr.loaded.getOrThrow()
            val model = ThermalSr.model(look.srModel).getOrThrow()
            ThermalSr.Session(model, if (look.srGpu == ThermalSr.AUTO) ThermalSr.autoChoice(model) else look.srGpu)
        }.onSuccess { sr = it; srFor = want; srFailed = null }
         .onFailure { srFailed = it.message ?: it.javaClass.simpleName; srFailedFor = want }
         .getOrNull()
    }

    private fun draw(t: FloatArray, w: Int, h: Int, look: Look, idx: Int, tMs: Long, from: Any, base: Float): Rendered {
        val emis = if (look.emisCustom) look.emissivity else base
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
        val gamma = if (look.autoGamma) autoGamma(disp, lo, hi, from) else look.gamma
        val lut0 = Palettes.lut(look.palette, gamma)
        var srNote = ""
        if (look.sr) {
            if (from !== srFrom || idx != srLast + 1 || (look.denoise && denoise.lastSceneCut)) srHistory.clear()
            srFrom = from; srLast = idx
            val session = srSession(look)
            if (session != null) {
                val out = runCatching { session.run(disp, srHistory, w, h, lo, hi, lut0) }
                out.onSuccess { argb ->
                    srHistory.addFirst(disp.copyOf())
                    while (srHistory.size > 2) srHistory.removeLast()
                    return Rendered(idx, tMs, t, w, h, argb.copyOf(), w * 4, h * 4, lo, hi, mn, mx, mnI, mxI,
                                    "SR ${session.model.name} · ${session.device} · %.1f ms".format(session.netMs()), emis,
                                    disp.copyOf(), gamma)
                }.onFailure { e -> session.close(); sr = null; srFailed = e.message ?: e.javaClass.simpleName; srFailedFor = "${look.srModel}/${look.srGpu}" }
            }
            srNote = srFailed ?: ""
        }
        val s = if (look.smooth) SCALE else 1
        val up = if (s > 1) ImageOps.resizeBicubic(disp, w, h, w * s, h * s) else disp
        val lut = lut0
        val k = 255f / (hi - lo)
        val argb = IntArray(up.size) { i ->
            val v = ((up[i] - lo) * k + 0.5f).toInt()
            lut[if (v < 0) 0 else if (v > 255) 255 else v]
        }
        return Rendered(idx, tMs, t, w, h, argb, w * s, h * s, lo, hi, mn, mx, mnI, mxI, srNote, emis,
                        if (disp === t) t else disp.copyOf(), gamma)
    }

    companion object {
        /** [t] (read at ε [base]) as [look] reads it: a converted copy when its emissivity is
         *  custom, [t] itself otherwise. */
        fun withEmissivity(t: FloatArray, base: Float, look: Look): FloatArray =
            if (look.emisCustom) Emissivity.convert(t.copyOf(), base, look.emissivity, look.reflected) else t

        /** A w × h field turned and mirrored as [look] says (the phone's orient: ImageOps.rotate,
         *  then flipHorizontal); [t] itself when it stays as it is. */
        fun orient(t: FloatArray, w: Int, h: Int, look: Look): FloatArray = orient(t, w, h, look.rotation, look.mirror)

        fun orient(t: FloatArray, w: Int, h: Int, rotation: Int, mirror: Boolean): FloatArray {
            var o = t
            if (rotation != 0) o = ImageOps.rotate(o, w, h, rotation)
            if (mirror) { val (cw, ch) = orientedSize(w, h, rotation); o = ImageOps.flipHorizontal(o, cw, ch) }
            return o
        }

        fun orientedSize(w: Int, h: Int, look: Look): Pair<Int, Int> = orientedSize(w, h, look.rotation)
        fun orientedSize(w: Int, h: Int, rotation: Int): Pair<Int, Int> = if (rotation % 180 == 0) w to h else h to w

        /** Display upscale when [Look.smooth] and Thermal SR is off or cannot run. */
        const val SCALE = 4
        /** The phone's default narrowest auto range, °C (ViewerViewModel.DEFAULT_MIN_SPAN). */
        const val MIN_SPAN = 1.0f
        /** Frames fed to the denoiser before a frame reached by a seek. */
        const val WARM_FRAMES = 8
        /** AUTO γ's glide, s (ViewerViewModel.GAMMA_TAU_S). */
        const val GAMMA_TAU_S = 1.0f
    }
}
