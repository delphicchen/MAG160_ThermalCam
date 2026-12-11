package com.magnity.viewer.usb

import android.hardware.usb.UsbDevice

/** Desktop stand-in for the phone's ThermalSources (usb/ThermalSources.kt there): only what
 *  the phone sources compiled here (Hik4117Source) call. */
object ThermalSources {
    fun idText(device: UsbDevice): String = "%04X:%04X".format(device.vendorId, device.productId)
}
