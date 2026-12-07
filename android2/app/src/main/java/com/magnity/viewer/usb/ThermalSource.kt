package com.magnity.viewer.usb

import android.content.Context
import android.hardware.usb.UsbDevice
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

object ThermalSources {
    /** VID/PID pairs a Tiny2C has streamed from on this phone (the viewer persists them);
     *  treated like the built-in ids from then on. */
    @Volatile var learned: Set<Pair<Int, Int>> = emptySet()

    /** A camera the viewer connects to without asking first (known VID/PID). */
    fun isKnown(device: UsbDevice): Boolean =
        MagDeviceWrapper.isMagnity(device) || Hik4117Source.isKnown(device) ||
            MobirSource.isKnown(device) || Tiny1Source.isKnown(device) || Tiny2cSource.isKnown(device) || (device.vendorId to device.productId) in learned

    /** [isKnown], or a UVC device that may be a Tiny2C under another id — Android's USB
     *  permission dialog is the user's say before it is opened. */
    fun isCandidate(device: UsbDevice): Boolean = isKnown(device) || Tiny2cSource.isUvc(device)

    /** "0A0A:2602" — what the viewer shows and what a device filter needs. */
    fun idText(device: UsbDevice): String = "%04X:%04X".format(device.vendorId, device.productId)

    /** What the viewer takes [device] for, for the device list; null = not a camera. */
    fun label(device: UsbDevice): String? = when {
        MagDeviceWrapper.isMagnity(device) -> "MAG160"
        Hik4117Source.isKnown(device) -> "HIK 4117"
        MobirSource.isKnown(device) -> "MobIR"
        Tiny1Source.isTiny1b(device) -> "Tiny1B"
        Tiny1Source.isKnown(device) -> "Tiny1C"
        isKnown(device) -> "Tiny2C"
        Tiny2cSource.isUvc(device) -> "UVC"
        else -> null
    }

    /** The source for [device], reusing [current] when it is already the right kind. */
    fun forDevice(device: UsbDevice, current: ThermalSource?): ThermalSource = when {
        MagDeviceWrapper.isMagnity(device) -> current as? MagDeviceWrapper ?: MagDeviceWrapper()
        Hik4117Source.isKnown(device) ->
            (current as? Hik4117Source)?.takeIf { it.device == device } ?: Hik4117Source(device)
        MobirSource.isKnown(device) ->
            (current as? MobirSource)?.takeIf { it.device == device } ?: MobirSource(device)
        Tiny1Source.isKnown(device) ->
            (current as? Tiny1Source)?.takeIf { it.device == device } ?: Tiny1Source(device)
        else -> (current as? Tiny2cSource)?.takeIf { it.device == device } ?: Tiny2cSource(device)
    }
}
