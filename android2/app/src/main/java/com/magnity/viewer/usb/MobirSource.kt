package com.magnity.viewer.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.util.Log
import com.guide.zm04c.ZX05AGuideInterfaceProxy
import com.guide.zm04c.io.DataOutputIr
import com.guide.zm04c.io.EnumImgParamType
import com.guide.zm04c.io.EnumInitType
import com.guide.zm04c.io.EnumParamType
import com.guide.zm04c.jni.INativeCallBack
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

/**
 * Guide Sensmart (高德智感) MobIR 2S / 2T — the SDK's ZX05A modules, 256×192 — through the
 * `zm04c` AAR of the vendor's ZM11A Android SDK 1.5.0.6 (`app/libs/guide/`, from
 * `高德魔热MobIR 2S - sdk.rar`). The SDK's high-level `GuideInterface` only forwards a ZX05A
 * to `ZX05AGuideInterfaceProxy`; this does the same calls directly, so none of its other
 * AARs (ASIC/MCU cores, OpenCV, the UI) are needed:
 *
 *  1. the USB device's file descriptor → `setUsbFileDescriptor` (its libusb takes it over)
 *  2. `createModuleInstance(MODE_ASIC_Y16_2)` → handle
 *  3. `registerImgCallBack`: each frame's Y16 (256×192, SET_ROTATION 0 = the sensor's own
 *     orientation; the viewer rotates and mirrors)
 *  4. `measureTempMatrix` → °C per pixel
 *
 * Gain = the module's measurement range: 0 (−20…150 °C) for HIGH, 1 (100…600 °C) for LOW.
 * Range, emissivity and rotation are (re)sent once frames flow — the module ignores them
 * before that. Up to 2.15.6 this sent `EnumITARange` ordinals (1 for HIGH, 3 for LOW), but
 * in MODE_ASIC_Y16_2 the native `GuideManager::setRange` takes only 0 or 1 (anything else:
 * −1, nothing sent) and treats any non-zero range as the high one: HIGH put a 2S in its
 * 100…600 °C range — what a 2S read flat at 31.8 °C after a while (12-05), while Guide's
 * app, which sets range 0, still saw a picture. The SDK's own demo never sets a range on a
 * ZX05A (its range call is for the ZX11A only).
 *
 * Should a picture still freeze (callbacks coming, every frame the same, or one value
 * everywhere), [frozenSince] reports it so the viewer can shutter and reconnect; commands
 * to the module go out one at a time ([cmd]).
 */
class MobirSource(val device: UsbDevice) : ThermalSource {

    companion object {
        private const val TAG = "MobirSource"
        const val W = 256
        const val H = 192
        private const val FPS = 25
        /** The module's ranges as the native `setRange` takes them in MODE_ASIC_Y16_2: 0 the
         *  normal one (Guide's app: −20…150 °C), 1 the high one (100…600 °C). The 2T (one
         *  range, no gain chip) is never sent one. */
        private const val RANGE_NORMAL = 0
        private const val RANGE_HIGH = 1

        /** USB product names of the ZX05A modules, as the SDK's `DeviceType` spells them
         *  ("MoblR" with a lower-case L is the SDK's own spelling) plus the correct one. */
        private val NAMES = setOf("MoblR 2S", "MoblR 2T", "MobIR 2S", "MobIR 2T")

        fun isKnown(device: UsbDevice): Boolean =
            runCatching { device.productName?.trim() }.getOrNull() in NAMES
    }

    override val kind = "mobir2s"
    private val is2T = runCatching { device.productName }.getOrNull()?.contains("2T") == true
    /** Guide's specs: 2S 7 mm lens, 25° → 128 / tan(12.5°); 2T 3.2 mm, 56° → 128 / tan(28°). */
    override val focalPx = if (is2T) 240.7f else 577.4f
    override val width = W
    override val height = H
    override val fps = FPS
    @Volatile override var frameCount = 0L; private set
    override val frameSignal = FrameSignal()

    private var conn: UsbDeviceConnection? = null
    @Volatile private var proxy: ZX05AGuideInterfaceProxy? = null
    @Volatile private var handle = 0L
    private val running = AtomicBoolean(false)

    private val lock = ReentrantLock()
    /** Commands to the module, one at a time. The SDK thread only ever tries it (a command
     *  may wait on frames from that very thread). */
    private val cmd = ReentrantLock()
    private var latestTemp: IntArray? = null
    // SDK thread only
    private var tempF = FloatArray(0)
    private var y16T = ShortArray(0)

    /** Wanted settings, sent on the first frame (and on change once frames flow). */
    @Volatile private var wantGain = Gain.HIGH
    @Volatile private var wantEmissivity = 0.95f
    @Volatile private var configured = false

    // what the SDK hands over, for [diag]
    @Volatile private var callbacks = 0L
    @Volatile private var lastW = 0
    @Volatile private var lastH = 0
    @Volatile private var lastY16Len = 0
    @Volatile private var matrixRet = 0
    @Volatile private var matrixMs = 0f
    @Volatile private var claimed = ""
    @Volatile private var rangeRet: Int? = null
    @Volatile private var afRet: Int? = null
    @Volatile private var shutterRet: String? = null

    // frozen-stream check (SDK thread; the counts for [diag])
    private var prevY16Hash = 0L
    private var prevTempHash = 0L
    @Volatile private var y16Min = 0
    @Volatile private var y16Max = 0
    @Volatile private var sameFrames = 0
    @Volatile override var frozenSince = 0L; private set
    // module identity and the raw USB frame, for [diag]: tells a protocol mismatch (raw
    // changing, Y16 frozen — e.g. firmware newer than this SDK) from a stuck module
    @Volatile private var fwText = "?"
    @Volatile private var snText = "?"
    @Volatile private var rawLen = 0
    @Volatile private var rawSame = 0
    private var prevRawHash = 0L

    override fun open(context: Context, onCaliProgress: (Int) -> Unit) {
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        check(usb.hasPermission(device)) { "no USB permission for %04x:%04x"
            .format(device.vendorId, device.productId) }
        val c = usb.openDevice(device) ?: throw RuntimeException("openDevice failed")
        conn = c
        // detach any kernel driver (newer Androids bind uvcvideo); libusb then works on the
        // same file descriptor, where these claims already count as its own
        claimed = (0 until device.interfaceCount).joinToString("") { i ->
            if (c.claimInterface(device.getInterface(i), true)) "+" else "-"
        }
        val p = ZX05AGuideInterfaceProxy()
        val fdRet = p.setUsbFileDescriptor(c.fileDescriptor.toLong())
        val h = p.createModuleInstance(EnumInitType.MODE_ASIC_Y16_2)
        if (h == 0L) {
            close()
            throw RuntimeException("Guide createModuleInstance failed (fd ret $fdRet)")
        }
        proxy = p
        handle = h
        fwText = readText { p.getFirmwareVersion(h, it) }
        snText = readText { p.getSerialNumber(h, it) }
        p.setImageParamsInt(h, EnumImgParamType.SET_ROTATION, 0)
        p.setRotate(0, W, H)
        Log.i(TAG, "open: %04x:%04x \"%s\" claimed=%s fdRet=%d".format(device.vendorId,
            device.productId, runCatching { device.productName }.getOrNull(), claimed, fdRet))
    }

    /** A NUL-padded string the SDK fills in (the demo uses 20 bytes); "?" when it fails. */
    private fun readText(read: (ByteArray) -> Int): String = runCatching {
        val b = ByteArray(64)
        val r = read(b)
        val s = String(b, Charsets.ISO_8859_1).substringBefore('\u0000').trim()
        if (r < 0 && s.isEmpty()) "? ($r)" else s.ifEmpty { "-" }
    }.getOrElse { "? (${it::class.java.simpleName})" }

    override fun start() {
        val p = proxy ?: throw IllegalStateException("camera not open")
        running.set(true)
        configured = false
        frozenSince = 0L; sameFrames = 0; prevY16Hash = 0L; prevTempHash = 0L
        rawSame = 0; prevRawHash = 0L
        p.registerImgCallBack(handle, callback, ByteArray(0), 1f)
        Log.i(TAG, "stream started")
    }

    // a plain Kotlin interface in the SDK (no `fun interface`): no SAM lambda
    private val callback = object : INativeCallBack {
        override fun ImageCallBack(dataOutputIr: DataOutputIr?, param: ByteArray?) {
            onFrame(dataOutputIr)
        }
    }

    private fun onFrame(out: DataOutputIr?) {
        callbacks++
        val p = proxy
        if (out == null || p == null || !running.get()) return
        val w = out.width; val h = out.height
        val y16 = out.y16Data
        lastW = w; lastH = h; lastY16Len = y16.size
        val n = W * H
        if (w * h != n || y16.size < n) return
        if (!configured && cmd.tryLock()) {   // busy: the next frame tries again
            try {
                configured = true
                p.setImageParamsInt(handle, EnumImgParamType.SET_ROTATION, 0)
                applyGain(p, wantGain)
                applyEmissivity(p, wantEmissivity)
            } finally {
                cmd.unlock()
            }
        }
        var mn = Int.MAX_VALUE; var mx = Int.MIN_VALUE; var hy = 1L
        for (i in 0 until n) {
            val v = y16[i].toInt()
            if (v < mn) mn = v
            if (v > mx) mx = v
            hy = hy * 31 + v
        }
        y16Min = mn; y16Max = mx
        val raw = out.rawData
        val rl = minOf(out.rawLength, raw?.size ?: 0)
        rawLen = rl
        if (raw != null && rl > 0) {
            var hr = 1L
            for (i in 0 until rl) hr = hr * 31 + raw[i]
            rawSame = if (hr == prevRawHash) rawSame + 1 else 0
            prevRawHash = hr
        }
        // 192×256 (a rotated output after all): back to 256 wide, as the viewer expects
        val src = if (w == W) y16 else transpose(y16, w, h)
        if (tempF.size != n) tempF = FloatArray(n)
        val t0 = System.nanoTime()
        matrixRet = p.measureTempMatrix(handle, src, 0, 0, W, H, tempF)
        matrixMs = (System.nanoTime() - t0) / 1e6f
        val buf = IntArray(n)
        val f = tempF
        var th = 1L; var tmn = Int.MAX_VALUE; var tmx = Int.MIN_VALUE
        for (i in 0 until n) {
            val v = f[i]
            val q = if (v.isFinite()) (v * 1000f).roundToInt() else 0
            buf[i] = q
            th = th * 31 + q
            if (q < tmn) tmn = q
            if (q > tmx) tmx = q
        }
        // a live sensor never sends the same frame twice, nor one value everywhere
        val stuck = hy == prevY16Hash || th == prevTempHash || tmn == tmx
        prevY16Hash = hy; prevTempHash = th
        if (!stuck) { sameFrames = 0; frozenSince = 0L }
        else { sameFrames++; if (frozenSince == 0L) frozenSince = SystemClock.elapsedRealtime() }
        lock.withLock { latestTemp = buf }
        frameCount++
        frameSignal.post()
    }

    /** [h] rows of [w] → [w] rows of [h] (90° turn; the viewer's own rotation does the rest). */
    private fun transpose(a: ShortArray, w: Int, h: Int): ShortArray {
        if (y16T.size != w * h) y16T = ShortArray(w * h)
        val o = y16T
        for (y in 0 until h) for (x in 0 until w) o[x * h + y] = a[y * w + x]
        return o
    }

    override fun getTemperatureData(): IntArray? = lock.withLock { latestTemp }

    override fun diag(): String {
        val fz = frozenSince
        return "Guide ZX05A cb=$callbacks frame ${lastW}x$lastH y16=$lastY16Len claim=$claimed\n" +
            "fw $fwText · sn $snText\nraw $rawLen B · same $rawSame\n" +
            "y16 $y16Min..$y16Max · same $sameFrames" +
            (if (fz == 0L) "" else " · frozen %.1f s".format((SystemClock.elapsedRealtime() - fz) / 1000f)) +
            "\nmatrix ret=$matrixRet %.1f ms · range ret=%s · af ret=%s · shutter ret=%s"
                .format(matrixMs, rangeRet ?: "-", afRet ?: "-", shutterRet ?: "-")
    }

    override fun sensorTemp(): Int? = null

    override fun setEmissivity(e: Float): Boolean {
        wantEmissivity = e.coerceIn(0.01f, 1f)
        val p = proxy ?: return false
        if (!configured) return true          // sent with the first frame
        return applyEmissivity(p, wantEmissivity)
    }

    private fun applyEmissivity(p: ZX05AGuideInterfaceProxy, e: Float): Boolean = try {
        cmd.withLock { p.setMeasureParamsFloat(handle, EnumParamType.SET_EMISS, e) >= 0 }
    } catch (t: Throwable) {
        Log.e(TAG, "SET_EMISS failed", t); false
    }

    /** The 2S's two ranges as Guide's app lists them; the 2T has one (no gain chip). */
    override fun gainSpan(g: Gain): ClosedFloatingPointRange<Float>? = if (is2T) null else when (g) {
        Gain.HIGH -> -20f..150f
        Gain.LOW -> 100f..600f
    }

    override fun setGain(g: Gain): Boolean {
        wantGain = g
        val p = proxy ?: return false
        if (!configured) return true          // sent with the first frame
        return applyGain(p, g)
    }

    private fun applyGain(p: ZX05AGuideInterfaceProxy, g: Gain): Boolean = if (is2T) true else try {
        // the native side compares with the range the module reports (parsed before each
        // frame reaches us): the same one is a no-op, another goes out as USB command 5
        val r = cmd.withLock {
            p.setMeasureRange(handle, if (g == Gain.HIGH) RANGE_NORMAL else RANGE_HIGH)
        }
        rangeRet = r
        r >= 0
    } catch (t: Throwable) {
        Log.e(TAG, "setMeasureRange $g failed", t); false
    }

    override fun triggerFfc(): Boolean = try {
        val p = proxy
        p != null && cmd.withLock { p.setMeasureParams(handle, EnumParamType.SHUTTER_NOW, "") >= 0 }
    } catch (t: Throwable) {
        Log.e(TAG, "SHUTTER_NOW failed", t); false
    }

    /** SHUTTER_OPEN / SHUTTER_CLOSE (2.15.8 test, the 2S whose frames froze): the native
     *  side sends USB command 59 / 60 (module codes 113 / 112) — the shutter blade only,
     *  nothing is stored. A module that believes its shutter is shut may freeze its output. */
    override fun shutter(open: Boolean): Boolean = try {
        val p = proxy
        if (p == null) false
        else cmd.withLock {
            p.setMeasureParams(handle, if (open) EnumParamType.SHUTTER_OPEN else EnumParamType.SHUTTER_CLOSE, "")
        }.also { shutterRet = (if (open) "open " else "close ") + it } >= 0
    } catch (t: Throwable) {
        Log.e(TAG, "SHUTTER_${if (open) "OPEN" else "CLOSE"} failed", t); false
    }

    /** The SDK's device table marks the ZX05A modules (2S, 2T) as AF capable; the Plus
     *  models are not ZX05A and never come here. */
    override val canFocus = true

    /** `AUTO_FOCUS` with 0, as the SDK demo's tap on the picture does. The demo goes through
     *  lib_temp's wrapper, which for a ZX05A turns every image parameter into SET_ROTATION,
     *  so this is the zm04c call the wrapper was meant to make. */
    override fun autoFocus(): Boolean = try {
        val p = proxy
        if (p == null || !configured) false
        else cmd.withLock { p.setImageParamsInt(handle, EnumImgParamType.AUTO_FOCUS, 0) }.also { afRet = it } >= 0
    } catch (t: Throwable) {
        Log.e(TAG, "AUTO_FOCUS failed", t); false
    }

    /** AF_NEAR / AF_FAR (coarse, USB command 52) and AF_FINE_NEAR / AF_FINE_FAR (command
     *  53): the library builds the direction into the command and ignores the value. A 2S
     *  moves on the coarse step only (field test 12-05). */
    override fun focusStep(near: Boolean, fine: Boolean): Boolean = try {
        val p = proxy
        val t = when {
            fine && near -> EnumImgParamType.AF_FINE_NEAR
            fine -> EnumImgParamType.AF_FINE_FAR
            near -> EnumImgParamType.AF_NEAR
            else -> EnumImgParamType.AF_FAR
        }
        if (p == null || !configured) false
        else cmd.withLock { p.setImageParamsInt(handle, t, 0) }.also { afRet = it } >= 0
    } catch (t: Throwable) {
        Log.e(TAG, "focus step failed", t); false
    }

    override fun stop() {
        running.set(false)
        val p = proxy ?: return
        runCatching { p.pauseCallBack(handle) }.onFailure { Log.e(TAG, "pauseCallBack failed", it) }
    }

    override fun close() {
        stop()
        val p = proxy.also { proxy = null }
        val h = handle.also { handle = 0L }
        if (p != null && h != 0L) {
            // let a command under way finish, but not wait forever on a stuck one
            val held = runCatching { cmd.tryLock(2, TimeUnit.SECONDS) }.getOrDefault(false)
            try {
                runCatching { p.destroyModuleInstance(h) }
                    .onFailure { Log.e(TAG, "destroyModuleInstance failed", it) }
            } finally {
                if (held) cmd.unlock()
            }
        }
        runCatching { conn?.close() }
        conn = null
        lock.withLock { latestTemp = null }
    }
}
