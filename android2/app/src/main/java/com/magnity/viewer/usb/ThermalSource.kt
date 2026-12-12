package com.magnity.viewer.usb

import android.content.Context
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A thermal camera on USB, as the viewer sees it: a stream of per-pixel temperature frames
 * in milli-Celsius ([getTemperatureData], row-major [width]×[height]) plus the few controls
 * the UI drives. [MagDeviceWrapper] (MAG160), [Tiny2cSource] (InfiRay AC020),
 * [Tiny1Source] (InfiRay Tiny1C / Tiny1B, IRUVC), [MobirSource] (Guide MobIR 2S / 2T) and
 * [Hik4117Source] (Hikvision TB-4117, diagnostic) implement it; [ThermalSources] picks one
 * for an attached device.
 *
 * Threading is the implementation's business — frames arrive on an SDK thread and
 * [getTemperatureData] hands the newest one to the processing loop.
 */
interface ThermalSource {
    /** Frame geometry (valid after [open]). */
    val width: Int
    val height: Int
    val fps: Int
    /** Short id keeping per-camera settings apart ("mag160", "tiny2c", "tiny1c", "tiny1b",
     *  "hik4117", "mobir2s"). */
    val kind: String
    /** Thermal lens focal length in native pixels — fusion's starting zoom. */
    val focalPx: Float
    /** Frames delivered since [start]; the loop watches it to spot a stalled stream. */
    val frameCount: Long
    /** False when frames may pause for long stretches (snapshot-rate sources, their own
     *  tests): the loop then never takes a quiet stream for a dead camera. */
    val stallRecovery: Boolean get() = true
    /** Since when (SystemClock.elapsedRealtime ms) frames have kept arriving frozen — the
     *  same picture over and over, or one value everywhere; 0 = live. Only sources that
     *  check report it (MobIR); the loop then shutters once, and later reconnects. */
    val frozenSince: Long get() = 0L

    /** Link and prepare the camera; [onCaliProgress] gets 0..100 when a download runs. */
    fun open(context: Context, onCaliProgress: (Int) -> Unit = {})
    fun start()
    fun stop()
    fun close()

    /** Latest frame in milli-Celsius, or null if none yet. */
    fun getTemperatureData(): IntArray?
    /** Shutter/housing temperature in milli-Celsius, when the camera reports one. */
    fun sensorTemp(): Int?
    fun setEmissivity(e: Float): Boolean
    fun triggerFfc(): Boolean

    /** Pictures of the camera's own video so far, while it has no temperatures for us
     *  (0 = temperatures, or no such fallback): the viewer then shows [videoFrame]. */
    val videoSeq: Long get() = 0L
    /** The camera's own, already coloured picture (HIK 4117 without its command channel):
     *  shown without readouts while [getTemperatureData] stays null. */
    fun videoFrame(): android.graphics.Bitmap? = null

    /** Camera-specific lines for the debug overlay (what the SDK delivers), if any. */
    fun diag(): String? = null

    /** [diag] with whatever is too long for the overlay — what Copy report copies. */
    fun diagDump(): String? = diag()

    /** Posted when a frame (or a [videoSeq] picture) lands, so the viewer's loop wakes on
     *  it instead of polling every few ms; null = the loop polls. */
    val frameSignal: FrameSignal? get() = null

    /** The °C span the camera measures at [g]; null for every gain = one fixed range. */
    fun gainSpan(g: Gain): ClosedFloatingPointRange<Float>? = null

    /** Switch the module to [g] (a USB command: call off the main thread); true when the
     *  camera took it. Frames right after a switch may still be the old gain's. */
    fun setGain(g: Gain): Boolean = false

    /** The module has a focus motor (Guide MobIR 2S / 2T); [autoFocus] drives it. */
    val canFocus: Boolean get() = false

    /** One autofocus pass (a USB command: call off the main thread); true when the camera
     *  took the command — the lens may still be moving when it returns. */
    fun autoFocus(): Boolean = false

    /** Move the focus one step nearer or farther ([fine]: the small step, which a MobIR 2S
     *  ignores); a USB command, call off the main thread. True when the camera took it. */
    fun focusStep(near: Boolean, fine: Boolean): Boolean = false

    /** Open or close the module's shutter by hand (MobIR, a debug test); a USB command,
     *  call off the main thread. True when the camera took it. */
    fun shutter(open: Boolean): Boolean = false

    /** The module has its own temporal noise filter the app can set ([setModuleTnr]). */
    val hasModuleTnr: Boolean get() = false

    /** Set the module's temporal filter: 0 = off … 3, −1 = the level it had at connect (a
     *  USB command: call off the main thread). Not stored in the module, so a replug brings
     *  its default back. True when the camera took it. */
    fun setModuleTnr(level: Int): Boolean = false

    /** The module runs its own auto-FFC schedule the app can set ([setFfcInterval]). */
    val hasFfcSchedule: Boolean get() = false

    /** The module's auto FFC: a fixed [seconds] (5–655), 0 = off (only a manual FFC), −1 =
     *  the schedule it had at connect (a USB command: call off the main thread). Not stored
     *  in the module. True when the camera took it. */
    fun setFfcInterval(seconds: Int): Boolean = false
}

/**
 * InfiRay's two detector gains (Guide calls them measurement ranges): HIGH = finer
 * steps up to ~150 °C, LOW = coarser steps up to ~400-550 °C.
 */
enum class Gain { HIGH, LOW }

/**
 * A source's "new frame" doorbell. Conflated: posts while nobody waits collapse into one,
 * and a post that lands between the loop's check and its [await] is not lost.
 */
class FrameSignal {
    private val ch = Channel<Unit>(Channel.CONFLATED)

    /** From the SDK's thread, once the frame is readable. Never blocks. */
    fun post() { ch.trySend(Unit) }

    /** Until the next [post], at most [timeoutMs] (the loop's stall checks keep running). */
    suspend fun await(timeoutMs: Long) { withTimeoutOrNull(timeoutMs) { ch.receive() } }
}
