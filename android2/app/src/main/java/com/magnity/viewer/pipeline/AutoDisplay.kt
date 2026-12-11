package com.magnity.viewer.pipeline

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * The auto display range's glide (the phone's live view and the desktop's live view): toward
 * each frame's target with a time constant of [tauS], so the picture does not pulse when
 * something warm enters or leaves the frame. [snap] makes the next [step] jump straight to its
 * target (a new stream, a new orientation). [step] runs on one thread; [snap] may come from any.
 */
class RangeGlide(private val tauS: Float = TAU_S) {
    @Volatile private var snapNext = true
    private var lo = 0f
    private var hi = 0f
    private var at = 0L

    fun snap() { snapNext = true }

    /** The glided range for this frame's target [tLo]…[tHi] at [nowNs], moving from
     *  [fromLo]…[fromHi] (by default the last range it gave; the phone passes the range it
     *  shows, which a manual range may have set meanwhile). */
    fun step(tLo: Float, tHi: Float, fromLo: Float = lo, fromHi: Float = hi,
             nowNs: Long = System.nanoTime()): Pair<Float, Float> {
        if (snapNext) {
            lo = tLo; hi = tHi; snapNext = false
        } else {
            val dt = ((nowNs - at) / 1e9f).coerceIn(0f, 1f)
            val k = 1f - exp(-dt / tauS)
            lo = fromLo + k * (tLo - fromLo); hi = fromHi + k * (tHi - fromHi)
        }
        at = nowNs
        return lo to hi
    }

    companion object {
        /** s; ViewerViewModel's former RANGE_TAU_S. */
        const val TAU_S = 0.4f
    }
}

/**
 * AUTO γ (the colour bar's AUTO): γ follows the scene so its median temperature gets the
 * palette's middle colour. The median's place m in the range, m^(1/γ) = ½ → γ = ln m / ln ½;
 * m is held to 0.25..0.71 (γ 2 … ½) so a nearly empty scene is not pushed to an extreme. Glides
 * (τ [TAU_S]) and moves in 0.05 steps; the first frame after [reset] takes its target directly.
 */
class AutoGamma {
    private var glide = 1f
    private var at = 0L

    fun reset() { at = 0L }

    /** The γ for field [a] shown over [lo]…[hi]. */
    fun update(a: FloatArray, lo: Float, hi: Float, nowNs: Long = System.nanoTime()): Float {
        val med = ImageOps.percentileRange(a, 50f, 50f).first
        val m = ((med - lo) / (hi - lo)).coerceIn(0.25f, 0.71f)
        val target = ln(m) / ln(0.5f)
        if (at == 0L) glide = target
        else glide += (1f - exp(-((nowNs - at) / 1e9f).coerceIn(0f, 1f) / TAU_S)) * (target - glide)
        at = nowNs
        return (glide * 20f).roundToInt() / 20f
    }

    companion object {
        /** s; ViewerViewModel's former GAMMA_TAU_S. */
        const val TAU_S = 1.0f
    }
}
