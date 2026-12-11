package com.magnity.desktop

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.hypot

/** A box on the sensor grid, corners inclusive. */
data class Roi(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
    val w get() = x1 - x0 + 1
    val h get() = y1 - y0 + 1

    companion object {
        fun of(a: Pair<Int, Int>, b: Pair<Int, Int>) =
            Roi(minOf(a.first, b.first), minOf(a.second, b.second), maxOf(a.first, b.first), maxOf(a.second, b.second))
    }
}

/** Mean / max / min of some pixels, °C. */
class Stats(val mean: Float, val max: Float, val min: Float)

/** A profile line between two sensor points, pixel units (a pixel's centre is at +0.5). */
data class Line(val ax: Float, val ay: Float, val bx: Float, val by: Float) {
    val length get() = hypot(bx - ax, by - ay)
}

/** What the picture's pointer does: pin a spot, draw a box, draw the profile line. */
enum class Tool { SPOT, ROI, LINE }

/** Readouts over a frame's temperatures (always the raw field, never the picture). */
object Analysis {
    /** Boxes at most; their colours. */
    const val MAX_ROIS = 8
    val ROI_COLOURS = intArrayOf(0x40E0D0, 0xFF80C0, 0xA0FF60, 0xFFB040, 0x80A0FF, 0xFFFF80, 0xC080FF, 0xFF6060)

    fun stats(raw: FloatArray, w: Int, h: Int, r: Roi): Stats {
        val x0 = r.x0.coerceIn(0, w - 1); val x1 = r.x1.coerceIn(0, w - 1)
        val y0 = r.y0.coerceIn(0, h - 1); val y1 = r.y1.coerceIn(0, h - 1)
        var s = 0.0; var mx = -Float.MAX_VALUE; var mn = Float.MAX_VALUE; var n = 0
        for (y in y0..y1) for (x in x0..x1) {
            val v = raw[y * w + x]; s += v; n++
            if (v > mx) mx = v
            if (v < mn) mn = v
        }
        return Stats((s / maxOf(n, 1)).toFloat(), mx, mn)
    }

    /** Temperatures along [l], every half pixel, bilinear between pixel centres. */
    fun profile(raw: FloatArray, w: Int, h: Int, l: Line): FloatArray {
        val n = maxOf(2, ceil(l.length * 2).toInt() + 1)
        return FloatArray(n) { i ->
            val t = i / (n - 1f)
            sample(raw, w, h, l.ax + (l.bx - l.ax) * t - 0.5f, l.ay + (l.by - l.ay) * t - 0.5f)
        }
    }

    private fun sample(raw: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, w - 1f); val cy = y.coerceIn(0f, h - 1f)
        val x0 = cx.toInt().coerceAtMost(w - 2).coerceAtLeast(0); val y0 = cy.toInt().coerceAtMost(h - 2).coerceAtLeast(0)
        val fx = (cx - x0).coerceIn(0f, 1f); val fy = (cy - y0).coerceIn(0f, 1f)
        val x1 = minOf(x0 + 1, w - 1); val y1 = minOf(y0 + 1, h - 1)
        val a = raw[y0 * w + x0] * (1 - fx) + raw[y0 * w + x1] * fx
        val b = raw[y1 * w + x0] * (1 - fx) + raw[y1 * w + x1] * fx
        return a * (1 - fy) + b * fy
    }

    /** Pixel counts in [bins] equal steps over [lo, hi] (values outside go to the end bins). */
    fun histogram(raw: FloatArray, bins: Int, lo: Float, hi: Float): IntArray {
        val out = IntArray(bins)
        val k = bins / maxOf(hi - lo, 1e-3f)
        for (v in raw) out[((v - lo) * k).toInt().coerceIn(0, bins - 1)]++
        return out
    }

    private fun f2(v: Float) = String.format(Locale.ROOT, "%.2f", v)

    /** One frame as CSV: [h] rows of [w] °C, the sensor's own layout. */
    fun frameCsv(raw: FloatArray, w: Int, h: Int): String = buildString(w * h * 7) {
        for (y in 0 until h) {
            for (x in 0 until w) { if (x > 0) append(','); append(f2(raw[y * w + x])) }
            append('\n')
        }
    }

    /** The header of a recording's per-frame table ([series]). */
    fun seriesHeader(spot: Pair<Int, Int>?, rois: List<Roi>): String = buildString {
        append("frame,time_s,max_C,min_C,centre_C")
        spot?.let { (x, y) -> append(",spot_${x}_${y}_C") }
        rois.forEachIndexed { i, r ->
            val tag = "R${i + 1}_${r.x0}_${r.y0}_${r.x1}_${r.y1}"
            append(",${tag}_mean_C,${tag}_max_C,${tag}_min_C")
        }
    }

    /** One row of it: frame [i]'s readouts. */
    fun seriesRow(i: Int, tMs: Long, raw: FloatArray, w: Int, h: Int, spot: Pair<Int, Int>?, rois: List<Roi>): String = buildString {
        var mx = -Float.MAX_VALUE; var mn = Float.MAX_VALUE
        for (v in raw) { if (v > mx) mx = v; if (v < mn) mn = v }
        val x0 = (w - 1) / 2; val x1 = w / 2; val y0 = (h - 1) / 2; val y1 = h / 2
        val c = (raw[y0 * w + x0] + raw[y0 * w + x1] + raw[y1 * w + x0] + raw[y1 * w + x1]) / 4f
        append(i).append(',').append(String.format(Locale.ROOT, "%.3f", tMs / 1000.0))
        append(',').append(f2(mx)).append(',').append(f2(mn)).append(',').append(f2(c))
        spot?.let { (x, y) -> append(',').append(f2(raw[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)])) }
        for (r in rois) { val s = stats(raw, w, h, r); append(',').append(f2(s.mean)).append(',').append(f2(s.max)).append(',').append(f2(s.min)) }
    }
}
