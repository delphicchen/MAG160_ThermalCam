package com.magnity.viewer.pipeline

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Flat field (the "lid" ring of a bigger or add-on lens), done in the app and reversible.
 * Such a lens leaves a ring that the module's own lid table, made for its stock lens, does
 * not remove: on a uniform scene the centre reads warmer than the edge (~3 °C on a tester's
 * Tiny1C). The user points the camera at something uniform, [Capture] averages [FRAMES]
 * frames into [CELL]-pixel cells and [FlatField] subtracts that map from every frame, in
 * sensor coordinates and relative to the centre: the centre reads as the camera says, the
 * edge is pulled to match. Between cell centres the map is bilinear, past the outer ones
 * linear, so a falloff that steepens toward the border keeps going (simulated rings 3–5 °C
 * deep: ≤ 35 mK off; a 2-D polynomial was 0.5–3.9 °C off on the sharp ones).
 *
 * One point only: exact at the temperature it was made at, approximate away from it.
 * Nothing is written to the camera — the module's own lid calibration is stored in its
 * flash and can't be taken back, so it is left alone.
 */
class FlatField private constructor(
    val w: Int, val h: Int,
    private val gw: Int, private val gh: Int,
    private val cellsMilliC: IntArray,
) {
    /** The largest correction anywhere, °C. */
    val spanC: Float = cellsMilliC.maxOf { abs(it) } / 1000f

    private val map: FloatArray by lazy { upsample(FloatArray(cellsMilliC.size) { cellsMilliC[it] / 1000f }, w, h, gw, gh) }

    /** Subtracts the ring from [t] (°C, sensor orientation); false when [t] is another size. */
    fun apply(t: FloatArray, tw: Int, th: Int): Boolean {
        if (tw != w || th != h || t.size < w * h) return false
        val m = map
        for (i in 0 until w * h) t[i] -= m[i]
        return true
    }

    fun encode(): String = "1,$w,$h,$gw,$gh;" + cellsMilliC.joinToString(",")

    companion object {
        /** Cell size, sensor pixels: a sharp ring still fits, the noise averages out. */
        const val CELL = 4
        /** Frames averaged: ~1.3 s at 25 fps, ~4 s on a MAG160. */
        const val FRAMES = 32
        /** A "ring" deeper than this was no uniform view (a hand, a lamp in the frame). */
        const val MAX_SPAN_C = 25f
        /** A lens ring is near point-symmetric about the centre; scene content rarely is. Share
         *  of the pattern that is not (0 = symmetric, 1 = a step or a tilt across the view):
         *  simulated rings with the lens up to ~20 % of the half-width off-centre stay under
         *  0.6; half a frame warm, a wall's gradient, a hand over part of it, an object in a
         *  corner come out at 0.73–1. */
        const val MAX_ASYMMETRY = 0.65f

        fun decode(s: String?): FlatField? = runCatching {
            val (head, body) = s!!.split(';', limit = 2)
            val p = head.split(',').map { it.toInt() }
            require(p[0] == 1)
            val cells = body.split(',').map { it.toInt() }.toIntArray()
            require(cells.size == p[3] * p[4] && p[3] >= 2 && p[4] >= 2)
            FlatField(p[1], p[2], p[3], p[4], cells)
        }.getOrNull()

        /** Cell values → a full map: bilinear between cell centres, linear past the outer ones. */
        private fun upsample(g: FloatArray, w: Int, h: Int, gw: Int, gh: Int): FloatArray {
            val out = FloatArray(w * h)
            val x0 = IntArray(w); val fx = FloatArray(w)
            for (x in 0 until w) {
                val v = (x + 0.5f) / CELL - 0.5f
                val i = floor(v).toInt().coerceIn(0, gw - 2)
                x0[x] = i; fx[x] = v - i
            }
            for (y in 0 until h) {
                val v = (y + 0.5f) / CELL - 0.5f
                val j = floor(v).toInt().coerceIn(0, gh - 2)
                val fy = v - j
                val r0 = j * gw; val r1 = r0 + gw
                for (x in 0 until w) {
                    val i = x0[x]; val f = fx[x]
                    val top = g[r0 + i] + (g[r0 + i + 1] - g[r0 + i]) * f
                    val bot = g[r1 + i] + (g[r1 + i + 1] - g[r1 + i]) * f
                    out[y * w + x] = top + (bot - top) * fy
                }
            }
            return out
        }
    }

    /** Averages [FRAMES] frames of a uniform view (°C, sensor orientation, before any
     *  flat field) into a [FlatField]. One thread. */
    class Capture(val w: Int, val h: Int) {
        private val sum = DoubleArray(w * h)
        var frames = 0; private set
        val done: Boolean get() = frames >= FRAMES

        fun add(t: FloatArray) {
            if (t.size < w * h || done) return
            for (i in 0 until w * h) sum[i] += t[i]
            frames++
        }

        /** The flat field, or null when the view was no uniform one: deeper than
         *  [MAX_SPAN_C] or less symmetric than [MAX_ASYMMETRY] allows. */
        fun result(): FlatField? {
            if (frames == 0) return null
            val gw = (w + CELL - 1) / CELL; val gh = (h + CELL - 1) / CELL
            if (gw < 2 || gh < 2) return null
            val g = FloatArray(gw * gh)
            for (j in 0 until gh) for (i in 0 until gw) {
                var s = 0.0; var n = 0
                for (y in j * CELL until minOf(h, (j + 1) * CELL))
                    for (x in i * CELL until minOf(w, (i + 1) * CELL)) { s += sum[y * w + x]; n++ }
                g[j * gw + i] = (s / n / frames).toFloat()
            }
            var mean = 0.0
            for (v in g) mean += v
            mean /= g.size
            var e2 = 0.0; var a2 = 0.0
            for (j in 0 until gh) for (i in 0 until gw) {
                val m = g[j * gw + i] - mean
                val r = g[(gh - 1 - j) * gw + (gw - 1 - i)] - mean
                e2 += m * m; a2 += (m - r) * (m - r)
            }
            val asym = kotlin.math.sqrt(a2 / g.size) / 2 / maxOf(kotlin.math.sqrt(e2 / g.size), 0.05)
            if (asym > MAX_ASYMMETRY) return null
            // relative to the centre (the mean of its four middle pixels on the map)
            val m = upsample(g, w, h, gw, gh)
            val x0 = (w - 1) / 2; val x1 = w / 2; val y0 = (h - 1) / 2; val y1 = h / 2
            val ref = (m[y0 * w + x0] + m[y0 * w + x1] + m[y1 * w + x0] + m[y1 * w + x1]) / 4f
            val cells = IntArray(g.size) { ((g[it] - ref) * 1000f).roundToInt() }
            if (cells.maxOf { abs(it) } > MAX_SPAN_C * 1000f) return null
            return FlatField(w, h, gw, gh, cells)
        }
    }
}
