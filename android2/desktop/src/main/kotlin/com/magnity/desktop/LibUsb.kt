package com.magnity.desktop

/**
 * libusb for the JVM (native/usb/ltusb_jni.cpp), under the Android USB stand-ins
 * (android/hardware/usb/Usb.kt). Linux: the system libusb-1.0; the kernel's driver is set
 * aside while an interface is claimed. Windows: the device needs the WinUSB driver (Zadig).
 */
object LibUsb {
    class Dev(val bus: Int, val address: Int, val vid: Int, val pid: Int)

    val loaded: Result<Unit> by lazy {
        runCatching { System.load(NativeFiles.extract(if (NativeFiles.windows) "ltusb.dll" else "libltusb.so").absolutePath) }
    }

    fun list(): List<Dev> = if (loaded.isFailure) emptyList() else runCatching {
        nativeList().mapNotNull { s -> s.split('\t').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 4 }?.let { Dev(it[0], it[1], it[2], it[3]) } }
    }.getOrDefault(emptyList())

    /** A handle, or throws with libusb's reason (LIBUSB_ERROR_ACCESS: no permission / driver). */
    fun open(vid: Int, pid: Int): Long {
        loaded.getOrThrow()
        val h = nativeOpen(vid, pid, -1, -1)
        if (h == 0L) throw IllegalStateException(nativeLastError())
        return h
    }

    fun descriptorsAt(bus: Int, address: Int): ByteArray? = nativeDescriptorsAt(bus, address)
    fun close(h: Long) = nativeClose(h)
    fun descriptors(h: Long): ByteArray = nativeDescriptors(h)
    fun strings(h: Long): Array<String> = nativeStrings(h)
    fun claim(h: Long, itf: Int) = nativeClaim(h, itf)
    fun release(h: Long, itf: Int) = nativeRelease(h, itf)
    fun setAlt(h: Long, itf: Int, alt: Int) = nativeSetAlt(h, itf, alt)
    fun control(h: Long, type: Int, req: Int, value: Int, index: Int, buf: ByteArray, off: Int, len: Int, timeout: Int) =
        nativeControl(h, type, req, value, index, buf, off, len, timeout)
    fun bulk(h: Long, ep: Int, buf: ByteArray, off: Int, len: Int, timeout: Int) = nativeBulk(h, ep, buf, off, len, timeout)
    fun lastError(): String = nativeLastError()

    @JvmStatic private external fun nativeLastError(): String
    @JvmStatic private external fun nativeList(): Array<String>
    @JvmStatic private external fun nativeOpen(vid: Int, pid: Int, bus: Int, addr: Int): Long
    @JvmStatic private external fun nativeDescriptorsAt(bus: Int, addr: Int): ByteArray?
    @JvmStatic private external fun nativeClose(h: Long)
    @JvmStatic private external fun nativeDescriptors(h: Long): ByteArray
    @JvmStatic private external fun nativeStrings(h: Long): Array<String>
    @JvmStatic private external fun nativeClaim(h: Long, itf: Int): Boolean
    @JvmStatic private external fun nativeRelease(h: Long, itf: Int): Boolean
    @JvmStatic private external fun nativeSetAlt(h: Long, itf: Int, alt: Int): Boolean
    @JvmStatic private external fun nativeControl(h: Long, type: Int, req: Int, value: Int, index: Int, buf: ByteArray,
                                                  off: Int, len: Int, timeout: Int): Int
    @JvmStatic private external fun nativeBulk(h: Long, ep: Int, buf: ByteArray, off: Int, len: Int, timeout: Int): Int
}
