// SPDX-License-Identifier: GPL-2.0-or-later
//
// Port of USB-descriptor concepts used by morse_driver usb.c (tag mm8108-2.2.3).
// Plain data classes so the endpoint-mapping logic can be unit-tested off-device.
package com.openmanet.halow.core.usb

/** One USB endpoint descriptor. [address] includes the direction bit (0x80 = IN). */
data class UsbEndpointInfo(
    val address: Int,
    /** bmAttributes: low 2 bits are the transfer type. */
    val attributes: Int,
    /** Raw wMaxPacketSize. See [maxPacketSize] for the value the Linux driver uses. */
    val rawMaxPacketSize: Int,
    val interval: Int,
) {
    /** usb_endpoint_num(): endpoint number without the direction bit. */
    val number: Int get() = address and 0x0F

    /** usb_endpoint_dir_in() */
    val isIn: Boolean get() = (address and 0x80) != 0

    val transferType: Int get() = attributes and 0x03

    /** usb_endpoint_maxp(): wMaxPacketSize bits 10:0 (the high bits are the HS multiplier). */
    val maxPacketSize: Int get() = rawMaxPacketSize and 0x7FF

    val isBulk: Boolean get() = transferType == TYPE_BULK
    val isInterrupt: Boolean get() = transferType == TYPE_INTERRUPT

    /** usb_endpoint_is_bulk_in() */
    val isBulkIn: Boolean get() = isBulk && isIn

    /** usb_endpoint_is_bulk_out() */
    val isBulkOut: Boolean get() = isBulk && !isIn

    /** usb_endpoint_is_int_in() */
    val isInterruptIn: Boolean get() = isInterrupt && isIn

    val typeName: String
        get() = when (transferType) {
            TYPE_CONTROL -> "control"
            TYPE_ISOCHRONOUS -> "isoc"
            TYPE_BULK -> "bulk"
            else -> "interrupt"
        }

    override fun toString(): String =
        "ep 0x%02X %s %s maxp=%d interval=%d".format(
            address, typeName, if (isIn) "IN" else "OUT", maxPacketSize, interval,
        )

    companion object {
        const val TYPE_CONTROL = 0
        const val TYPE_ISOCHRONOUS = 1
        const val TYPE_BULK = 2
        const val TYPE_INTERRUPT = 3
    }
}

data class UsbInterfaceInfo(
    val id: Int,
    val alternateSetting: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val endpoints: List<UsbEndpointInfo>,
)

data class UsbDeviceInfo(
    val vendorId: Int,
    val productId: Int,
    val deviceClass: Int,
    val deviceName: String,
    val manufacturer: String?,
    val product: String?,
    val serial: String?,
    val interfaces: List<UsbInterfaceInfo>,
) {
    val vidPid: String get() = "%04x:%04x".format(vendorId, productId)

    /** True when VID/PID is the one morse_driver usb.c binds for MM810x. */
    val isMorseMm810x: Boolean
        get() = vendorId == MorseUsbIds.VENDOR_ID && productId == MorseUsbIds.MM810X_PRODUCT_ID
}

/** usb.c:24-26 */
object MorseUsbIds {
    const val VENDOR_ID = 0x325b
    const val MM610X_PRODUCT_ID = 0x6100 // exists in usb.c but is NOT in morse_usb_table
    const val MM810X_PRODUCT_ID = 0x8100
}
