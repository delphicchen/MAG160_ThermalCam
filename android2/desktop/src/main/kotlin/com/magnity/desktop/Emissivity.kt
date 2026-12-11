package com.magnity.desktop

import kotlin.math.exp

/**
 * Emissivity on the computer, after the camera: the temperatures a camera or a recording gives
 * assume some ε (its own setting: [LiveSource.baseEmissivity], [MgtFile.emissivity]); this
 * turns them into what an ε of the user's choice gives, through the 8–14 µm band radiance a
 * microbolometer sees:
 *
 *   L_seen = ε₀·L(T₀) + (1 − ε₀)·L(T_refl)       (what the reading at ε₀ stands for)
 *   L(T)   = (L_seen − (1 − ε)·L(T_refl)) / ε    (the same radiance read at ε)
 *
 * T_refl is the reflected (surroundings') temperature. Nothing is sent to the camera.
 */
object Emissivity {
    private const val T_MIN = -80f          // °C, the table's span
    private const val T_MAX = 1600f
    private const val STEP = 0.05f
    private val n = ((T_MAX - T_MIN) / STEP).toInt() + 1

    /** Band radiance (arbitrary units) at T_MIN + i·STEP. */
    private val table: FloatArray by lazy { FloatArray(n) { band(T_MIN + it * STEP) } }

    /** ∫ Planck over 8–14 µm (Simpson, 120 steps); relative values only matter. */
    private fun band(tC: Float): Float {
        val t = tC + 273.15
        val c2 = 14387.77                       // hc/k, µm·K
        val steps = 120; val a = 8.0; val b = 14.0; val hStep = (b - a) / steps
        fun f(l: Double) = 1.0 / (l * l * l * l * l * (exp(c2 / (l * t)) - 1.0))
        var s = f(a) + f(b)
        for (i in 1 until steps) s += f(a + i * hStep) * if (i % 2 == 1) 4 else 2
        return (s * hStep / 3 * 1e4).toFloat()
    }

    fun radiance(tC: Float): Float {
        val x = ((tC.coerceIn(T_MIN, T_MAX) - T_MIN) / STEP)
        val i = x.toInt().coerceAtMost(n - 2); val f = x - i
        return table[i] * (1 - f) + table[i + 1] * f
    }

    /** The temperature whose band radiance is [l] (clamped to the table). */
    fun temperature(l: Float): Float {
        val tb = table
        if (l <= tb[0]) return T_MIN
        if (l >= tb[n - 1]) return T_MAX
        var lo = 0; var hi = n - 1
        while (hi - lo > 1) { val m = (lo + hi) ushr 1; if (tb[m] <= l) lo = m else hi = m }
        return T_MIN + (lo + (l - tb[lo]) / (tb[hi] - tb[lo])) * STEP
    }

    /** [t] read at ε [from] → the same scene read at ε [to], reflected [reflC] °C; in place. */
    fun convert(t: FloatArray, from: Float, to: Float, reflC: Float): FloatArray {
        if (kotlin.math.abs(from - to) < 1e-4f) return t
        val e0 = from.coerceIn(0.01f, 1f); val e1 = to.coerceIn(0.01f, 1f)
        val lr = radiance(reflC)
        for (i in t.indices) {
            val seen = e0 * radiance(t[i]) + (1 - e0) * lr
            t[i] = temperature((seen - (1 - e1) * lr) / e1)
        }
        return t
    }
}
