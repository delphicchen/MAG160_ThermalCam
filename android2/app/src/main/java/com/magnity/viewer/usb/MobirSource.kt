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
 * Range: in MODE_ASIC_Y16_2 the native `GuideManager::setRange` takes only 0 or 1. 2.15.7
 * sent 0 for HIGH and 1 for LOW, but that mapping was worked out on a 2S whose frames had
 * already frozen. The SDK demo (what the 2S's owner uses, 12-07) sends 1 on EVERY frame
 * (`UnityActivity.zX05AProcessingData`, "工业低温" default), and at ΔAD ≈ 0 range 1 read
 * 31.8 °C, range 0 −28.4 °C — so 1 is likely the normal −20…150 °C one (unconfirmed).
 *
 * 2.15.8-test3/4 (the friend's 2S, 12-05 – 12-07): no gain chip, focus, auto-shutter or
 * reconnect; the Debug panel picks how to start ([testDemoStart]: like the demo — one
 * interface, setInterface, rotation 3, a pause before the stream — or like 2.15), and the
 * overlay / Copy report show the USB interfaces and the 512-byte info block the library
 * keeps from each frame ([nativeVideoInfo]). test3 showed live Y16 in every start but one
 * temperature everywhere, in Guide's own app too, with the module reporting range 1 — and
 * the 2S has one range only. test4 sends no range on connect; the Debug panel sends 0 or 1
 * once ([sendRange]). Commands go out one at a time ([cmd]).
 */
class MobirSource(val device: UsbDevice) : ThermalSource {

    companion object {
        private const val TAG = "MobirSource"
        const val W = 256
        const val H = 192
        private const val FPS = 25
        /** `Surface.ROTATION_270` — the demo's rotation for a phone held upright. */
        private const val DEMO_ROTATION = 3
        /** The demo opens the module on USB attach and starts the stream on a tap. */
        private const val DEMO_PAUSE_MS = 2000L

        /** test switch (Debug panel), for the next connect; not saved. test3: the start
         *  makes no difference, so test4 starts like 2.15 (upright picture). */
        @Volatile var testDemoStart = false

        init {
            // [nativeVideoInfo]; the pipeline loads the same library, a failure only costs
            // the info block
            runCatching { System.loadLibrary("magviewer_ncnn") }
                .onFailure { Log.e(TAG, "magviewer_ncnn not loaded", it) }
        }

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
    @Volatile private var wantEmissivity = 0.95f
    @Volatile private var configured = false
    // this connection's test switch (read once in open)
    private var demoStart = false
    private var rotation = 0

    // what the SDK hands over, for [diag]
    @Volatile private var callbacks = 0L
    @Volatile private var lastW = 0
    @Volatile private var lastH = 0
    @Volatile private var lastY16Len = 0
    @Volatile private var matrixRet = 0
    @Volatile private var matrixMs = 0f
    @Volatile private var claimed = ""
    /** The last one-shot range ([sendRange]): "0 ret 0 @cb 123". */
    @Volatile private var rangeSent = "-"
    // temperatures of the last frame (milli-°C), for [diag]
    @Volatile private var tMin = 0
    @Volatile private var tMax = 0
    @Volatile private var tCtr = 0
    @Volatile private var y16Ctr = 0
    @Volatile private var afRet: Int? = null
    @Volatile private var shutterRet: String? = null
    @Volatile private var usbDesc = ""
    @Volatile private var cbParamLen = -1

    // frozen-stream check (SDK thread; the counts for [diag])
    private var prevY16Hash = 0L
    private var prevTempHash = 0L
    @Volatile private var y16Min = 0
    @Volatile private var y16Max = 0
    @Volatile private var sameFrames = 0
    /** Since when frames have kept arriving frozen; only shown — test3 keeps the viewer's
     *  automatic shutter and reconnect off, so [frozenSince] stays 0. */
    @Volatile private var stuckSince = 0L
    // module identity and the raw USB frame, for [diag]: tells a protocol mismatch (raw
    // changing, Y16 frozen — e.g. firmware newer than this SDK) from a stuck module
    @Volatile private var fwText = "?"
    @Volatile private var snText = "?"
    @Volatile private var rawLen = 0
    @Volatile private var rawSame = 0
    private var prevRawHash = 0L
    // the library's 512-byte info block of the last frame (SDK thread writes, [diag] reads)
    private val info = ByteArray(512)
    private val infoPrev = ByteArray(512)
    @Volatile private var infoRet: Int? = null
    @Volatile private var infoReads = 0
    @Volatile private var infoChanges = 0

    /** Copies the info block into [out] (512 B): 0 = copied, < 0 = none (see mobir_diag.cpp). */
    private external fun nativeVideoInfo(out: ByteArray): Int

    override fun open(context: Context, onCaliProgress: (Int) -> Unit) {
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        check(usb.hasPermission(device)) { "no USB permission for %04x:%04x"
            .format(device.vendorId, device.productId) }
        val c = usb.openDevice(device) ?: throw RuntimeException("openDevice failed")
        conn = c
        demoStart = testDemoStart
        rotation = if (demoStart) DEMO_ROTATION else 0
        usbDesc = describeInterfaces()
        claimed = if (demoStart) {
            // the demo (lib_temp USBIrDeviceManager): the one interface with 3 endpoints at
            // alternate setting 0, setInterface, then claim
            val intf = (0 until device.interfaceCount).map { device.getInterface(it) }
                .firstOrNull { it.endpointCount == 3 && it.alternateSetting == 0 }
                ?: device.getInterface(0)
            val set = c.setInterface(intf)
            val cl = c.claimInterface(intf, true)
            "demo if${intf.id} set${if (set) "+" else "-"} claim${if (cl) "+" else "-"}"
        } else {
            // 2.15: detach any kernel driver (newer Androids bind uvcvideo) from every
            // interface; libusb then works on the same file descriptor
            (0 until device.interfaceCount).joinToString("") { i ->
                if (c.claimInterface(device.getInterface(i), true)) "+" else "-"
            }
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
        // firmware / serial come from the info block, filled only once frames flow: read
        // in [onFrame] (reading them here gave "V0.0.0.00000000" and an empty serial)
        fwText = "?"; snText = "?"
        p.setImageParamsInt(h, EnumImgParamType.SET_ROTATION, rotation)
        p.setRotate(rotation, W, H)
        Log.i(TAG, "open: %04x:%04x \"%s\" claimed=%s fdRet=%d usb=%s".format(device.vendorId,
            device.productId, runCatching { device.productName }.getOrNull(), claimed, fdRet, usbDesc))
        if (demoStart) Thread.sleep(DEMO_PAUSE_MS)
    }

    /** Every interface (alternate settings count as their own) and its endpoints:
     *  `if0/0 c255.0.0 [02bo 81bi 83bi]` — class.subclass.protocol, then address, b bulk /
     *  i interrupt / s isochronous / c control, o out / i in. */
    private fun describeInterfaces(): String = runCatching {
        (0 until device.interfaceCount).joinToString(" | ") { i ->
            val f = device.getInterface(i)
            val eps = (0 until f.endpointCount).joinToString(" ") { e ->
                val ep = f.getEndpoint(e)
                "%02x%s%s".format(ep.address, when (ep.type) {
                    android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK -> "b"
                    android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_INT -> "i"
                    android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_ISOC -> "s"
                    else -> "c"
                }, if (ep.direction == android.hardware.usb.UsbConstants.USB_DIR_IN) "i" else "o")
            }
            "if${f.id}/${f.alternateSetting} c${f.interfaceClass}.${f.interfaceSubclass}.${f.interfaceProtocol} [$eps]"
        }
    }.getOrElse { "? (${it::class.java.simpleName})" }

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
        stuckSince = 0L; sameFrames = 0; prevY16Hash = 0L; prevTempHash = 0L
        rawSame = 0; prevRawHash = 0L
        rangeSent = "-"; infoReads = 0; infoChanges = 0; infoRet = null
        p.registerImgCallBack(handle, callback, ByteArray(0), 1f)
        Log.i(TAG, "stream started")
    }

    // a plain Kotlin interface in the SDK (no `fun interface`): no SAM lambda
    private val callback = object : INativeCallBack {
        override fun ImageCallBack(dataOutputIr: DataOutputIr?, param: ByteArray?) {
            cbParamLen = param?.size ?: -1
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
                // the demo sets its rotation once, before the stream
                if (!demoStart) p.setImageParamsInt(handle, EnumImgParamType.SET_ROTATION, rotation)
                applyEmissivity(p, wantEmissivity)
            } finally {
                cmd.unlock()
            }
        }
        // firmware, serial and the info block: the library's copies of the last frame (no
        // USB), on the 2nd frame and then once a second
        if (callbacks == 2L || callbacks % FPS == 0L) readInfo(p)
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
        // before the matrix: the library subtracts its AD offset from src in place
        val yc = src[(H / 2) * W + W / 2].toInt()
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
        tMin = tmn; tMax = tmx; tCtr = buf[(H / 2) * W + W / 2]; y16Ctr = yc
        val stuck = hy == prevY16Hash || th == prevTempHash || tmn == tmx
        prevY16Hash = hy; prevTempHash = th
        if (!stuck) { sameFrames = 0; stuckSince = 0L }
        else { sameFrames++; if (stuckSince == 0L) stuckSince = SystemClock.elapsedRealtime() }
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

    /** SDK thread: firmware / serial and the 512-byte info block, all copies the library
     *  keeps of the last frame. */
    private fun readInfo(p: ZX05AGuideInterfaceProxy) {
        fwText = readText { p.getFirmwareVersion(handle, it) }
        snText = readText { p.getSerialNumber(handle, it) }
        val r = runCatching { nativeVideoInfo(info) }.getOrElse { -200 }
        infoRet = r
        if (r == 0) {
            if (infoReads > 0 && !info.contentEquals(infoPrev)) infoChanges++
            infoReads++
            synchronized(infoPrev) { info.copyInto(infoPrev) }
        }
    }

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun s16(b: ByteArray, o: Int) = u16(b, o).toShort().toInt()

    /** The info block's fields as the library's `parseHotData` reads them (offsets in hex;
     *  temperatures in 0.01 °C), plus how many reads changed it. */
    private fun infoLine(): String {
        val r = infoRet ?: return "info -"
        if (r != 0 || infoReads == 0) return "info ret=$r"
        val b = synchronized(infoPrev) { infoPrev.copyOf() }
        val nz = b.count { it.toInt() != 0 }
        return "info nz=$nz reads=$infoReads chg=$infoChanges · @00 %04x @04 %dx%d\n"
            .format(u16(b, 0), u16(b, 4), u16(b, 6)) +
            "@10 %d %d %d %d · @18 %02x @1a %02x · @4c %d · @140 %d · @1f6 %d @1f8 %d".format(
                s16(b, 0x10), s16(b, 0x12), s16(b, 0x14), s16(b, 0x16),
                b[0x18].toInt() and 0xff, b[0x1a].toInt() and 0xff, u16(b, 0x4c),
                s16(b, 0x140), u16(b, 0x1f6), u16(b, 0x1f8))
    }

    override fun getTemperatureData(): IntArray? = lock.withLock { latestTemp }

    override fun diag(): String {
        val fz = stuckSince
        return "Guide ZX05A cb=$callbacks frame ${lastW}x$lastH y16=$lastY16Len param=$cbParamLen\n" +
            "test4 start=${if (demoStart) "demo" else "2.15"} rot=$rotation claim=$claimed\n" +
            "fw $fwText · sn $snText\nraw $rawLen B · same $rawSame\n" +
            "y16 $y16Min..$y16Max · same $sameFrames" +
            (if (fz == 0L) "" else " · frozen %.1f s".format((SystemClock.elapsedRealtime() - fz) / 1000f)) +
            "\nT %.2f..%.2f °C · ctr %.2f °C (y16 %d) · matrix ret=$matrixRet %.1f ms"
                .format(tMin / 1000f, tMax / 1000f, tCtr / 1000f, y16Ctr, matrixMs) +
            "\nrange sent: $rangeSent" +
            "\n" + infoLine()
    }

    /** [diag] plus the USB interfaces and the whole info block in hex — for Copy report. */
    override fun diagDump(): String = buildString {
        append(diag())
        append("\nusb ").append(usbDesc)
        val b = synchronized(infoPrev) { infoPrev.copyOf() }
        if (infoReads > 0) for (row in 0 until 32) {
            append("\n%03x:".format(row * 16))
            for (i in 0 until 16) append(" %02x".format(b[row * 16 + i].toInt() and 0xff))
        }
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

    // test3/4: no gain chip ([gainSpan] null for both): only [sendRange] sends a range

    /** test4: [r] (0 or 1) to the module once — the native side sends USB command 5 only
     *  when the module reports another range; the module keeps it across reconnects. IO
     *  thread. Returns the native result, null when not connected. */
    fun sendRange(r: Int): Int? = try {
        val p = proxy
        if (p == null || !configured) null
        else cmd.withLock { p.setMeasureRange(handle, r) }.also {
            rangeSent = "$r ret $it @cb $callbacks"
            Log.i(TAG, "range $r sent: $it")
        }
    } catch (t: Throwable) {
        Log.e(TAG, "setMeasureRange $r failed", t); null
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

    /** The SDK's device table marks the ZX05A modules (2S, 2T) as AF capable, but the demo
     *  never lets a focus command through to one (lib_temp turns them into SET_ROTATION);
     *  test3/4 send none: no AF button, auto AF or volume-key focus. */
    override val canFocus = false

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
