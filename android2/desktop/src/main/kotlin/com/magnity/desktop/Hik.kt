package com.magnity.desktop

import android.content.Context
import android.hardware.usb.UsbDevice
import com.magnity.viewer.usb.Hik4117Source
import kotlin.concurrent.thread

/**
 * The Hikvision TB-4117 on the PC: the phone's own Hik4117Source.kt (its USB protocol, both
 * firmware generations, the stream test that finds a live temperature stream) running on the
 * Android USB stand-ins over libusb (LibUsb). Linux: the kernel's UVC driver is set aside while
 * it runs (the .deb's udev rule gives the user access). Windows: the module needs the WinUSB
 * driver (Zadig) — after which the vendor's own software no longer sees it until the
 * driver is put back.
 *
 * As on the phone: the stream test runs by itself on connect when no live stream is known
 * yet (seconds usually, up to about a minute; snapshots at ~2 frames/s meanwhile); body-temperature compensation is
 * off while connected; ε is set to 1.00 in the module (the phone sets its own value; both
 * are put back on close) and converted here (Emissivity).
 */
class HikSource : LiveSource {
    private val src: Hik4117Source
    private var lastCount = -1L
    @Volatile private var testing: Thread? = null
    override val label: String
    override val width: Int
    override val height: Int
    override val baseEmissivity: Float
    override val canFfc = true

    init {
        val dev = UsbDevice.open(Hik4117Source.VID, Hik4117Source.PID)
        src = Hik4117Source(dev)
        try {
            src.open(Context()) {}
            src.start()
        } catch (e: Throwable) {
            runCatching { src.close() }
            throw e
        }
        width = src.width; height = src.height
        label = "HIK 4117 · ${width}×$height"
        // the module's temperatures at ε 1, converted here; if it refuses, its own (often 0.95)
        baseEmissivity = if (runCatching { src.setEmissivity(1f) }.getOrDefault(false)) 1f else 0.95f
        if (src.autoTest) testing = thread(name = "hik4117-test", isDaemon = true) { runCatching { src.runStreamTest() } }
    }

    override fun next(timeoutMs: Int): FloatArray? {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val n = src.frameCount
            if (n != lastCount && n > 0) {
                val t = src.getTemperatureData()
                if (t != null && t.size >= width * height) {
                    lastCount = n
                    return FloatArray(width * height) { t[it] / 1000f }
                }
            }
            if (System.currentTimeMillis() >= until) return null
            Thread.sleep(10)
        }
    }

    override fun diag(): String {
        val d = src.diag().lines()
        return d.take(2).joinToString(" · ") + if (testing?.isAlive == true) " · ${S.hikTesting}" else ""
    }

    override fun ffc() { thread(isDaemon = true) { runCatching { src.triggerFfc() } } }

    /** What open/start and the stream test found, for a report. */
    fun report(): String = src.report()

    override fun close() {
        testing?.join(70_000)
        src.close()
    }

    companion object {
        /** A 4117 on USB (VID 2BDF, PID 0101). */
        fun present(): Boolean = LibUsb.list().any { it.vid == Hik4117Source.VID && it.pid == Hik4117Source.PID }
    }
}
