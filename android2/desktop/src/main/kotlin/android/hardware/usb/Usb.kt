package android.hardware.usb

import com.magnity.desktop.LibUsb

/*
 * Stand-ins for Android's USB host classes, over libusb (com.magnity.desktop.LibUsb): what the
 * phone's camera sources (usb/Hik4117Source.kt) call, with Android's meaning — a UsbInterface
 * per alternate setting, transfers returning bytes moved or a negative number.
 */

object UsbConstants {
    const val USB_DIR_OUT = 0
    const val USB_DIR_IN = 0x80
    const val USB_ENDPOINT_XFER_CONTROL = 0
    const val USB_ENDPOINT_XFER_ISOC = 1
    const val USB_ENDPOINT_XFER_BULK = 2
    const val USB_ENDPOINT_XFER_INT = 3
    const val USB_CLASS_VIDEO = 14
    const val USB_CLASS_VENDOR_SPEC = 255
    const val USB_TYPE_CLASS = 0x20
    const val USB_TYPE_STANDARD = 0
    const val USB_TYPE_VENDOR = 0x40
}

class UsbEndpoint(val address: Int, val attributes: Int, val maxPacketSize: Int, val interval: Int) {
    val type get() = attributes and 3
    val direction get() = address and 0x80
    val endpointNumber get() = address and 0x0f
}

class UsbInterface(val id: Int, val alternateSetting: Int, val interfaceClass: Int, val interfaceSubclass: Int,
                   val interfaceProtocol: Int, private val endpoints: List<UsbEndpoint>) {
    val endpointCount get() = endpoints.size
    fun getEndpoint(i: Int) = endpoints[i]
}

/** A device as libusb opened it ([handle]); its interfaces parsed from [raw]. */
class UsbDevice internal constructor(val handle: Long, val raw: ByteArray, val manufacturerName: String?,
                                     val productName: String?, val deviceName: String) {
    val vendorId = u16(8)
    val productId = u16(10)
    private val interfaces: List<UsbInterface> = parse()
    val interfaceCount get() = interfaces.size
    fun getInterface(i: Int) = interfaces[i]

    private fun u16(o: Int) = if (raw.size >= o + 2) (raw[o].toInt() and 255) or ((raw[o + 1].toInt() and 255) shl 8) else 0

    private fun parse(): List<UsbInterface> {
        class Itf(val id: Int, val alt: Int, val cls: Int, val sub: Int, val proto: Int) { val eps = mutableListOf<UsbEndpoint>() }
        val out = mutableListOf<Itf>()
        var o = 0
        while (o + 2 <= raw.size) {
            val len = raw[o].toInt() and 255
            if (len < 2 || o + len > raw.size) break
            fun b(i: Int) = raw[o + i].toInt() and 255
            when (b(1)) {
                4 -> if (len >= 9) out += Itf(b(2), b(3), b(5), b(6), b(7))
                5 -> if (len >= 7) out.lastOrNull()?.eps?.add(UsbEndpoint(b(2), b(3), b(4) or (b(5) shl 8), b(6)))
            }
            o += len
        }
        return out.map { UsbInterface(it.id, it.alt, it.cls, it.sub, it.proto, it.eps) }
    }

    override fun toString() = deviceName

    companion object {
        /** The device at [bus]/[address], not opened ([handle] 0): its descriptors only. */
        fun peek(bus: Int, address: Int): UsbDevice? =
            LibUsb.descriptorsAt(bus, address)?.let { UsbDevice(0L, it, null, null, "$bus/$address") }

        /** [vid]:[pid] opened (the first such device); the caller closes it through the
         *  UsbDeviceConnection that [UsbManager.openDevice] gives. */
        fun open(vid: Int, pid: Int): UsbDevice {
            val h = LibUsb.open(vid, pid)
            val s = LibUsb.strings(h)
            return UsbDevice(h, LibUsb.descriptors(h), s.getOrNull(0)?.ifEmpty { null }, s.getOrNull(1)?.ifEmpty { null },
                             "%04x:%04x".format(vid, pid))
        }
    }
}

class UsbDeviceConnection internal constructor(private val dev: UsbDevice) {
    private var h = dev.handle
    val rawDescriptors: ByteArray get() = dev.raw

    fun claimInterface(intf: UsbInterface, force: Boolean): Boolean = h != 0L && LibUsb.claim(h, intf.id)
    fun releaseInterface(intf: UsbInterface): Boolean = h != 0L && LibUsb.release(h, intf.id)
    fun setInterface(intf: UsbInterface): Boolean = h != 0L && LibUsb.setAlt(h, intf.id, intf.alternateSetting)

    fun controlTransfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, length: Int, timeout: Int): Int =
        controlTransfer(requestType, request, value, index, buffer, 0, length, timeout)

    fun controlTransfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, offset: Int, length: Int,
                        timeout: Int): Int =
        if (h == 0L) -1 else LibUsb.control(h, requestType, request, value, index, buffer ?: ByteArray(0), offset,
                                            if (buffer == null) 0 else length, timeout)

    fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, length: Int, timeout: Int): Int =
        bulkTransfer(endpoint, buffer, 0, length, timeout)

    fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int =
        if (h == 0L) -1 else LibUsb.bulk(h, endpoint.address, buffer, offset, length, timeout)

    @Synchronized fun close() { if (h != 0L) { LibUsb.close(h); h = 0L } }
}

/** Permission is the OS's business on the PC (udev rule, WinUSB): opening tells. */
class UsbManager {
    fun hasPermission(device: UsbDevice) = true
    fun openDevice(device: UsbDevice): UsbDeviceConnection? = UsbDeviceConnection(device)
}
