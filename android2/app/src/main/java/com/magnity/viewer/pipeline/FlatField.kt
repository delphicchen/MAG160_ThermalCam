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
        /** The two halves of the capture may differ by this much in any cell (after their
         *  common shift — drift, an FFC — is taken off): more and the view moved. Cells
         *  average 4×4 px × 16 frames, so noise stays well under 0.1 °C. */
        const val MAX_MOVE_C = 0.5f
        /** Under this the lens shows no ring to speak of: saved, but said so. (2.17.6 also
         *  refused a pattern that was not point-symmetric: a stock lens's residual pattern
         *  — fixed-pattern noise, a tilt from a warm side — is not, so it was always
         *  refused; the user judges the view now.) */
        const val SMALL_C = 0.3f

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

    /** What a [Capture] came to: [field] null when refused — the view changed by [movedC]
     *  (> [MAX_MOVE_C]) or spans [spanC] (> [MAX_SPAN_C]). */
    class Result(val field: FlatField?, val spanC: Float, val movedC: Float) {
        val moved: Boolean get() = movedC > MAX_MOVE_C
        val small: Boolean get() = this.field != null && spanC < SMALL_C
    }

    /** Averages [FRAMES] frames of a uniform view (°C, sensor orientation, before any
     *  flat field) into a [FlatField]. One thread. */
    class Capture(val w: Int, val h: Int) {
        private val sum = DoubleArray(w * h)
        private val first = DoubleArray(w * h)       // the first half alone: did the view move?
        var frames = 0; private set
        val done: Boolean get() = frames >= FRAMES

        fun add(t: FloatArray) {
            if (t.size < w * h || done) return
            for (i in 0 until w * h) sum[i] += t[i]
            frames++
            if (frames == FRAMES / 2) sum.copyInto(first)
        }

        private fun cells(a: DoubleArray, n: Int, gw: Int, gh: Int) = FloatArray(gw * gh).also { g ->
            for (j in 0 until gh) for (i in 0 until gw) {
                var s = 0.0; var c = 0
                for (y in j * CELL until minOf(h, (j + 1) * CELL))
                    for (x in i * CELL until minOf(w, (i + 1) * CELL)) { s += a[y * w + x]; c++ }
                g[j * gw + i] = (s / c / n).toFloat()
            }
        }

        fun result(): Result {
            val gw = (w + CELL - 1) / CELL; val gh = (h + CELL - 1) / CELL
            if (frames < FRAMES || gw < 2 || gh < 2) return Result(null, 0f, 0f)
            val g = cells(sum, frames, gw, gh)
            // moved: the halves' cell difference, their common shift (drift, FFC) taken off
            val half = FRAMES / 2
            val a = cells(first, half, gw, gh)
            val d = FloatArray(g.size) { 2 * g[it] - a[it] - a[it] }   // second half − first
            val shift = d.average().toFloat()
            val moved = d.maxOf { abs(it - shift) }
            // relative to the centre (the mean of its four middle pixels on the map)
            val m = upsample(g, w, h, gw, gh)
            val x0 = (w - 1) / 2; val x1 = w / 2; val y0 = (h - 1) / 2; val y1 = h / 2
            val ref = (m[y0 * w + x0] + m[y0 * w + x1] + m[y1 * w + x0] + m[y1 * w + x1]) / 4f
            val cells = IntArray(g.size) { ((g[it] - ref) * 1000f).roundToInt() }
            val span = cells.maxOf { abs(it) } / 1000f
            val ok = moved <= MAX_MOVE_C && span <= MAX_SPAN_C
            return Result(if (ok) FlatField(w, h, gw, gh, cells) else null, span, moved)
        }
    }
}
