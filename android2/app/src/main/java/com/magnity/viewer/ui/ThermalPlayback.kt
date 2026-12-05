package com.magnity.viewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.magnity.viewer.media.ThermalStream
import com.magnity.viewer.pipeline.ImageOps
import com.magnity.viewer.pipeline.Palettes
import com.magnity.viewer.pipeline.TemporalDenoise
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A saved temperature capture (.mgt) opened for review: one decoded frame at a time,
 * palette-mapped for display, with the numbers still behind every pixel so a position
 * can be measured after the fact.
 *
 * Frames are read on demand (fixed stride = one seek), so scrubbing a long recording
 * costs one frame of memory, not the whole file.
 *
 * The picture goes the live view's way: temporal denoise (when it is on) and the upscaler
 * the live view uses (Thermal SR with the frames before, Anime4K, bicubic or native). The
 * numbers stay the recorded ones. Stepping on by one frame continues the filter; any other
 * jump first runs the [WARM_FRAMES] frames before it through, so a frame looks the same
 * however it was reached.
 */
class ThermalPlayback(private val reader: ThermalStream.Reader, val name: String) {

    companion object {
        /** Frames run through the filter before a frame reached by a jump. */
        private const val WARM_FRAMES = 8
        /** Fields kept for a multi-frame upscaler, as in the live view. */
        private const val HISTORY_MAX = 4
    }

    val w = reader.width
    val h = reader.height
    val frameCount = reader.frameCount
    val emissivity = reader.emissivity
    val startEpochMs = reader.startEpochMs

    var index by mutableIntStateOf(0); private set
    var bitmap by mutableStateOf<android.graphics.Bitmap?>(null); private set
    var tempMin by mutableFloatStateOf(0f); private set
    var tempMax by mutableFloatStateOf(0f); private set
    var minPos by mutableIntStateOf(0); private set
    var maxPos by mutableIntStateOf(0); private set
    var scaleLo by mutableFloatStateOf(0f); private set
    var scaleHi by mutableFloatStateOf(1f); private set
    /** Time of the shown frame since the start of the capture. */
    var tMs by mutableLongStateOf(0L); private set
    /** Tapped position in the native grid, null = none. */
    var spot by mutableStateOf<Pair<Int, Int>?>(null)
    /** Dragged area (right/bottom exclusive), as in the live view; one of the two at a time. */
    var roiBox by mutableStateOf<android.graphics.Rect?>(null)

    fun setSpot(x: Int, y: Int) { roiBox = null; spot = x to y }
    fun setBox(r: android.graphics.Rect) { spot = null; roiBox = r }
    fun clearRoi() { spot = null; roiBox = null }
    var showMin by mutableStateOf(true)
    var showMax by mutableStateOf(true)

    private var field: FloatArray? = null

    fun spotCelsius(): Float? {
        val (x, y) = spot ?: return null
        if (x < 0 || y < 0 || x >= w || y >= h) return null
        return field?.getOrNull(y * w + x)
    }

    /** SPOT's pixel or the box's mean on the shown frame, °C. */
    fun roiCelsius(): Float? {
        val b = roiBox ?: return spotCelsius()
        return ImageOps.boxMean(field ?: return null, w, h, b)
    }

    fun seekTo(i: Int) { index = i.coerceIn(0, frameCount - 1) }
    fun step(d: Int) = seekTo(index + d)

    /** Decode and render frame [i]; file and pixel work stay off the main thread. */
    // the picture's filter state (under [lock]): denoise, the fields before, and what
    // they belong to
    private val lock = Mutex()
    private val denoise = TemporalDenoise()
    private val history = ArrayDeque<FloatArray>()
    private var filteredUpTo = -1
    private var filterKey: Any? = null

    /** [t] through the denoiser into the history; returns it and the fields before it. */
    private fun feed(t: FloatArray, dnOn: Boolean, strength: Float): Pair<FloatArray, List<FloatArray>> {
        val shown = if (dnOn) {
            denoise.strength = strength
            denoise.apply(t, 0).copyOf().also { if (denoise.lastSceneCut) history.clear() }
        } else t
        val before = history.toList()
        history.addFirst(shown)
        while (history.size > HISTORY_MAX) history.removeLast()
        return shown to before
    }

    /** Decode and render frame [i] with [vm]'s look; file and pixel work stay off the main
     *  thread, the upscaling on the live view's render thread. */
    suspend fun show(i: Int, vm: ViewerViewModel) {
        val idx = i.coerceIn(0, frameCount - 1)
        val lut = Palettes.lut(vm.paletteName, vm.displayGamma)
        val minSpan = vm.minSpan
        val dnOn = vm.temporalDenoise
        val strength = vm.temporalStrength
        val r = lock.withLock { withContext(Dispatchers.IO) {
            val f = reader.frame(idx)
            val t = f.temps
            var mn = Float.MAX_VALUE; var mx = -Float.MAX_VALUE
            var mnI = 0; var mxI = 0
            for (p in t.indices) {
                val v = t[p]
                if (v < mn) { mn = v; mnI = p }
                if (v > mx) { mx = v; mxI = p }
            }
            val key = dnOn to strength
            if (idx != filteredUpTo + 1 || key != filterKey) {
                denoise.reset(); history.clear(); filterKey = key
                for (j in maxOf(0, idx - WARM_FRAMES) until idx) feed(reader.frame(j).temps, dnOn, strength)
            }
            val (shown, before) = feed(t, dnOn, strength)
            filteredUpTo = idx
            // same auto range as the live view, so a capture looks like what was on screen
            val (lo, hi) = ImageOps.autoRange(shown, minSpan)
            val bmp = vm.renderForPlayback(shown, w, h, lo, hi, before, lut)
            Rendered(f.tMs, t, mn, mx, mnI, mxI, lo, hi, bmp)
        } }
        index = idx
        field = r.field
        tMs = r.tMs
        tempMin = r.min; tempMax = r.max
        minPos = r.minPos; maxPos = r.maxPos
        scaleLo = r.lo; scaleHi = r.hi
        bitmap = r.bitmap
    }

    private class Rendered(
        val tMs: Long, val field: FloatArray,
        val min: Float, val max: Float, val minPos: Int, val maxPos: Int,
        val lo: Float, val hi: Float, val bitmap: android.graphics.Bitmap,
    )

    fun close() = reader.close()
}
