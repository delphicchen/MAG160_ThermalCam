package com.magnity.desktop

import java.io.File

/** A camera (or a stand-in for one) the window shows live. Read and closed on one thread. */
interface LiveSource : AutoCloseable {
    val label: String
    val width: Int
    val height: Int

    /** The next frame's temperatures, °C, row-major; null on a timeout. Throws when gone. */
    fun next(timeoutMs: Int): FloatArray?
    fun diag(): String = ""
    /** The emissivity its temperatures assume (Emissivity converts them to the user's): the
     *  module's or SDK's own setting; the factory reading, 1.0, where nothing else is known. */
    val baseEmissivity: Float get() = 1f
    /** Has a shutter calibration (FFC) to trigger by hand; [ffc] may come from any thread. */
    val canFfc: Boolean get() = false
    fun ffc() {}
}

/** An entry of the camera list; [open] runs off the UI thread. [needsSdk]: the MAG160,
 *  whose vendor SDK the user points to once (Mag160). */
class CameraChoice(val title: String, val detail: String, val needsSdk: Boolean = false, val open: () -> LiveSource)

/**
 * Thermal modules that stream temperatures inside an ordinary UVC YUYV frame — the layouts
 * the phone app reads (usb/Tiny1Source.kt, usb/Tiny2cSource.kt). [Generic] is any other
 * camera, its brightness shown as if it were °C: a check of the path without a thermal camera.
 */
enum class CameraKind(val title: String, val fmt: UvcRaw.Format?, val w: Int, val h: Int) {
    /** 256×384: its own YUYV picture, then 256×192 temperatures, u16 in 1/64 K (Tiny1B's 2020
     *  firmware 1/16 K — told apart by the values, as the phone does). */
    TINY1("Tiny1C / Tiny1B", UvcRaw.Format("YUYV", 256, 384), 256, 192),
    /** 256×386: YUYV picture, 2 info rows, then 256×192 temperatures in 1/64 K. */
    TINY2C("Tiny2C", UvcRaw.Format("YUYV", 256, 386), 256, 192),
    GENERIC("", null, 0, 0);

    /** Temperatures from one frame's bytes into [out] (w × h). */
    fun decode(b: ByteArray, n: Int, w: Int, h: Int, out: FloatArray): Boolean = when (this) {
        TINY1 -> u16Kelvin(b, n, 256 * 192 * 2, out, auto = true)
        TINY2C -> u16Kelvin(b, n, 256 * 192 * 2 + 256 * 2 * 2, out, auto = false)
        GENERIC -> {
            if (n < w * h * 2) false
            else { for (i in 0 until w * h) out[i] = (b[i * 2].toInt() and 0xff) / 8f + 10f; true }
        }
    }

    companion object {
        fun of(f: UvcRaw.Format): CameraKind = entries.firstOrNull { it.fmt == f } ?: GENERIC

        private fun u16Kelvin(b: ByteArray, n: Int, off: Int, out: FloatArray, auto: Boolean): Boolean {
            if (n < off + out.size * 2) return false
            var sum = 0L
            for (i in out.indices) {
                val v = (b[off + 2 * i].toInt() and 0xff) or ((b[off + 2 * i + 1].toInt() and 0xff) shl 8)
                out[i] = v.toFloat(); sum += v
            }
            // ÷64 puts any real scene at raw ≥ 14 700, ÷16 below 14 000 (Tiny1Source.scaleShift)
            val div = if (!auto || sum / out.size >= 14_000) 64f else 16f
            for (i in out.indices) out[i] = out[i] / div - 273.15f
            return true
        }
    }
}

/** A thermal camera on UVC (or any camera, for [CameraKind.GENERIC]). */
class UvcSource(private val dev: UvcRaw.Device, private val fmt: UvcRaw.Format) : LiveSource {
    val kind = CameraKind.of(fmt)
    override val width = if (kind == CameraKind.GENERIC) fmt.w else kind.w
    override val height = if (kind == CameraKind.GENERIC) fmt.h else kind.h
    override val label = (kind.title.ifEmpty { null } ?: dev.name) + " · $fmt"
    private val stream = UvcRaw.open(dev.id, fmt)
    private val buf = ByteArray(fmt.w * fmt.h * 2 + 4096)
    private var frames = 0L
    private var short = 0L
    private var lastLen = 0

    override fun next(timeoutMs: Int): FloatArray? {
        val n = stream.read(buf, timeoutMs)
        if (n == 0) return null
        lastLen = n
        val out = FloatArray(width * height)
        if (!kind.decode(buf, n, width, height, out)) { short++; return null }
        frames++
        return out
    }

    override fun diag() = "${dev.name} · $fmt · $frames frames · $short short · last $lastLen B"
    override fun close() = stream.close()

    companion object {
        /** Every camera with the format to open it in: a thermal layout first, else the
         *  smallest YUYV (GENERIC). */
        fun candidates(): List<Pair<UvcRaw.Device, UvcRaw.Format>> = UvcRaw.list().mapNotNull { d ->
            val f = d.formats.firstOrNull { CameraKind.of(it) != CameraKind.GENERIC }
                ?: d.formats.filter { it.fourcc == "YUYV" }.minByOrNull { it.w * it.h }
            f?.let { d to it }
        }.sortedBy { (_, f) -> if (CameraKind.of(f) == CameraKind.GENERIC) 1 else 0 }

        fun choices(): List<CameraChoice> = candidates().map { (d, f) ->
            val kind = CameraKind.of(f)
            CameraChoice(kind.title.ifEmpty { d.name },
                         if (kind == CameraKind.GENERIC) "$f — ${S.otherCamera}" else "${d.name} · $f") { UvcSource(d, f) }
        }
    }
}

/** A recording played as if it were a camera, in real time and looping — to try the live
 *  view and recording without one. */
class ReplaySource(file: File) : LiveSource {
    private val f = MgtFile(file)
    private val times = LongArray(f.frameCount) { f.timeOf(it) }
    override val label = "${file.name} (replay)"
    override val width = f.width
    override val height = f.height
    private var i = 0
    private var t0 = System.nanoTime()

    override fun next(timeoutMs: Int): FloatArray? {
        if (i >= f.frameCount) { i = 0; t0 = System.nanoTime() }
        val due = t0 + (times[i] - times[0]) * 1_000_000
        val wait = (due - System.nanoTime()) / 1_000_000
        if (wait > timeoutMs) { Thread.sleep(timeoutMs.toLong()); return null }
        if (wait > 0) Thread.sleep(wait)
        return f.frame(i++).temps
    }

    override fun close() = f.close()
}
