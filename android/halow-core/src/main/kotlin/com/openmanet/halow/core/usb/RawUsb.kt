// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.usb

/**
 * The only thing [MorseBus] needs from the platform: synchronous bulk transfers.
 * `:app` implements this over UsbDeviceConnection.bulkTransfer; tests use
 * [com.openmanet.halow.core.fake.FakeMorseDevice].
 *
 * Both calls return the number of bytes transferred, or a negative value on error/timeout
 * (this deliberately mirrors UsbDeviceConnection.bulkTransfer's contract).
 */
interface RawUsb {
    fun bulkOut(ep: UsbEndpointInfo, data: ByteArray, length: Int, timeoutMs: Int): Int
    fun bulkIn(ep: UsbEndpointInfo, buffer: ByteArray, length: Int, timeoutMs: Int): Int
}

/** Failure of a bus operation. [Detached] corresponds to the -ENODEV exits when !ATTACHED. */
sealed class MorseUsbException(message: String) : Exception(message) {
    class Detached : MorseUsbException("device detached (MORSE_USB_FLAG_ATTACHED clear)")
    class TransferFailed(what: String, val result: Int) :
        MorseUsbException("$what failed (result=$result)")

    class ShortTransfer(what: String, val expected: Int, val actual: Int) :
        MorseUsbException("$what short transfer: expected $expected, got $actual")
}

/**
 * Debug transaction log, the equivalent of morse_usb_buff_log() (usb.c:119-142).
 * Tags used by the Linux driver: "CMDBUF: ", "WR-DATA: ", "RD-DATA: ".
 */
interface UsbTrace {
    /** Callers check this first so no hex formatting happens when tracing is off. */
    val enabled: Boolean

    fun log(tag: String, data: ByteArray, length: Int)

    object None : UsbTrace {
        override val enabled: Boolean = false
        override fun log(tag: String, data: ByteArray, length: Int) = Unit
    }
}

object HexDump {
    /**
     * `"%02X "` per byte like usb.c:132-136, but capped at [maxBytes] — the Linux driver logs the
     * whole buffer to dmesg, which would swamp an on-screen console with 16 KiB firmware chunks.
     */
    fun format(data: ByteArray, length: Int = data.size, maxBytes: Int = 64): String {
        val n = minOf(length, maxBytes)
        val sb = StringBuilder(n * 3 + 24)
        for (i in 0 until n) {
            sb.append("%02X".format(data[i].toInt() and 0xFF))
            if (i != n - 1) sb.append(' ')
        }
        if (length > n) sb.append(" ... (+").append(length - n).append(" bytes)")
        return sb.toString()
    }
}
